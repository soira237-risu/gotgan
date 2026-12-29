package com.quickfiles.app

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.IntentCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.quickfiles.app.storage.Incoming
import com.quickfiles.app.storage.StorageAccess
import com.quickfiles.app.ui.ExplorerViewModel
import com.quickfiles.app.ui.PendingTransfer
import com.quickfiles.app.ui.PickRequest
import com.quickfiles.app.ui.WorkspaceScreen
import com.quickfiles.app.ui.theme.GotganTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private var hasStorageAccess by mutableStateOf(false)
    private var settingsUnavailable by mutableStateOf(false)
    private lateinit var models: List<ExplorerViewModel>
    private val ownerPrompt: (() -> Unit) -> Unit = { confirmOwner(it) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Seed before composition: a recreated Activity must not briefly revoke an existing grant.
        hasStorageAccess = Environment.isExternalStorageManager()
        models = listOf("A", "B").map { tab ->
            ViewModelProvider(this, viewModelFactory { initializer { ExplorerViewModel(application, createSavedStateHandle(), tab) } })[tab, ExplorerViewModel::class.java]
        }
        models.forEach { it.unlocker = ownerPrompt }
        enableEdgeToEdge()
        setContent {
            GotganTheme {
                WorkspaceScreen(
                    first = models[0],
                    second = models[1],
                    hasPermission = hasStorageAccess,
                    settingsUnavailable = settingsUnavailable,
                    onSettings = {
                        settingsUnavailable = !StorageAccess.openSettings(this)
                    },
                )
            }
        }
        // A picker request stays in force across recreation; received files are copied only once.
        preparePicker(intent)
        if (savedInstanceState == null) receive(intent)
        if (android.os.Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 100)
    }

    override fun onStop() {
        super.onStop()
        // Favorites, recent folders and free space may have changed while the app was open.
        com.quickfiles.app.widget.HomeWidget.refresh(this)
    }

    override fun onDestroy() {
        // The models outlive this Activity; the prompt must not keep it alive.
        models.forEach { if (it.unlocker === ownerPrompt) it.unlocker = null }
        super.onDestroy()
    }

    /**
     * Asks for a strong fingerprint/face or the screen lock before the vault opens. The vault key in the Keystore
     * only works for a short while after this succeeds, so passing the prompt is what actually unlocks it.
     */
    private fun confirmOwner(onPassed: () -> Unit) {
        val model = models[activeIndex()]
        if (getSystemService(android.app.KeyguardManager::class.java)?.isDeviceSecure != true) {
            model.notice("잠금 보관함을 쓰려면 먼저 휴대폰 설정에서 화면 잠금(PIN, 패턴 또는 비밀번호)을 설정해 주세요."); return
        }
        val authenticators = android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG or android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL
        val firstUse = !AppGraph.get(this).repository.vault.isSetUp
        android.hardware.biometrics.BiometricPrompt.Builder(this)
            .setTitle(if (firstUse) "잠금 보관함 만들기" else "잠금 보관함 열기")
            .setSubtitle(if (firstUse) "보관함 파일은 이 휴대폰의 화면 잠금으로 암호화됩니다. 화면 잠금을 없애면 보관함을 열 수 없습니다." else "지문이나 화면 잠금으로 본인을 확인합니다.")
            .setAllowedAuthenticators(authenticators)
            .build()
            .authenticate(android.os.CancellationSignal(), mainExecutor, object : android.hardware.biometrics.BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: android.hardware.biometrics.BiometricPrompt.AuthenticationResult) { onPassed() }
                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    if (errorCode != android.hardware.biometrics.BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED && errorCode != android.hardware.biometrics.BiometricPrompt.BIOMETRIC_ERROR_CANCELED)
                        model.notice("본인 확인을 하지 못했습니다. $errString")
                }
            })
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        preparePicker(intent)
        receive(intent)
    }

    override fun onResume() {
        super.onResume()
        // A special permission is granted/revoked outside the app, not through a runtime dialog.
        hasStorageAccess = Environment.isExternalStorageManager()
        if (hasStorageAccess) settingsUnavailable = false
        com.quickfiles.app.ui.UiDateFormats.invalidate()
        // Free space and volumes may have changed while away, e.g. after formatting in system settings.
        AppGraph.get(this).repository.volumes.refreshAsync()
        // Files may have arrived from other apps while away; open phone folders show them without a manual refresh.
        models.forEach { it.revalidate() }
    }

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        if (isTopResumedActivity) RecentsCoordinator.foreground(this)
    }

    private fun activeIndex() = AppGraph.get(this).workspace.state.value.active

    /** ACTION_GET_CONTENT: browsing works as usual, but tapping a file returns it to the asking app. */
    private fun preparePicker(intent: Intent?) {
        if (intent?.action != Intent.ACTION_GET_CONTENT) { models.forEach { it.picker = null }; return }
        val types = (intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.toList() ?: listOfNotNull(intent.type)).filter { it.isNotBlank() }
        val request = PickRequest(types, intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false), deliver = ::deliverPicked, cancel = {
            setResult(RESULT_CANCELED); finish()
        })
        models.forEach { it.picker = request }
    }

    private fun deliverPicked(uris: List<Uri>) {
        if (uris.isEmpty() || isFinishing) return
        val result = Intent().addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (uris.size == 1) result.data = uris.single()
        result.clipData = ClipData.newUri(contentResolver, "곳간", uris.first()).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
        setResult(RESULT_OK, result)
        finish()
    }

    /** Share ("곳간에 저장") asks where to save; "open with 곳간" shows the file in the built-in viewer. */
    private fun receive(intent: Intent?) {
        intent ?: return
        val shortcut = com.quickfiles.app.ui.FolderShortcuts.location(intent)
        val action = intent.action
        if (shortcut == null && action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE && action != Intent.ACTION_VIEW) return
        // Wait until WorkspaceController restores the saved active tab, so cold-start intents target the right tab.
        val copy = Intent(intent)
        lifecycleScope.launch {
            AppGraph.get(this@MainActivity).workspace.state.first { it.ready }
            val owner = activeIndex()
            val model = models[owner]
            shortcut?.let { model.openShortcut(it); return@launch }
            when (copy.action) {
                Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> {
                    val extras = if (copy.action == Intent.ACTION_SEND) listOfNotNull(IntentCompat.getParcelableExtra(copy, Intent.EXTRA_STREAM, Uri::class.java))
                        else IntentCompat.getParcelableArrayListExtra(copy, Intent.EXTRA_STREAM, Uri::class.java).orEmpty().filterNotNull()
                    val streams = extras.ifEmpty {
                        copy.clipData?.let { clip -> (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri } }.orEmpty()
                    }
                    val items: List<Incoming> = streams.map { Incoming.Content(it) }.ifEmpty {
                        copy.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.takeIf { it.isNotBlank() }
                            ?.let { listOf(Incoming.Text(it, copy.getStringExtra(Intent.EXTRA_SUBJECT))) }.orEmpty()
                    }
                    if (items.isEmpty()) { model.notice("받은 내용이 없습니다."); return@launch }
                    model.receive(items, "곳간에 저장") { locations ->
                        AppGraph.get(this@MainActivity).workspace.prepare(PendingTransfer(owner, locations, move = false, received = true))
                    }
                }
                Intent.ACTION_VIEW -> {
                    val uri = copy.data ?: return@launch
                    model.receive(listOf(Incoming.Content(uri)), "곳간으로 열기") { locations -> model.openReceived(locations.single()) }
                }
            }
        }
    }
}
