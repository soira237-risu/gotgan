package com.quickfiles.app.storage

import android.content.Context
import android.os.Environment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first

class StorageRepository(context: Context, private val additionalProvider: (suspend (String) -> StorageProvider?)? = null, backgroundScope: CoroutineScope? = null) {
    /** Keeps the two-argument trailing-lambda constructor (`StorageRepository(context) { provider }`) source-compatible. */
    constructor(context: Context, additionalProvider: (suspend (String) -> StorageProvider?)?) : this(context, additionalProvider, null)

    val connections = ConnectionStore(context.applicationContext)
    val local = LocalStorageProvider(Environment.getExternalStorageDirectory()) { Environment.isExternalStorageManager() }
    val volumes = RemovableVolumes(context, backgroundScope)
    val inbox = Inbox(
        java.io.File(context.applicationContext.filesDir, "inbox"),
        authorityOwner = { context.applicationContext.packageManager.resolveContentProvider(it, 0)?.packageName },
        ownPackage = context.applicationContext.packageName,
    )
    val offline = OfflineStore(java.io.File(context.applicationContext.filesDir, "offline"), loadImmediately = backgroundScope == null)
    /** Decrypted copies go to `vault-open`, which the file provider may share while the vault is unlocked. */
    val vault = Vault(java.io.File(context.applicationContext.filesDir, "vault"), java.io.File(context.applicationContext.filesDir, "vault-open"), KeystoreGuard(), wipeScope = backgroundScope)

    init {
        if (backgroundScope != null) offline.loadAsync(backgroundScope)
    }
    suspend fun provider(id: String): StorageProvider {
        additionalProvider?.invoke(id)?.let { return it }
        if (id == LOCAL_SOURCE) return local
        if (id == INBOX_SOURCE) return inbox.provider
        if (id == OFFLINE_SOURCE) return offline.provider
        if (id == VAULT_SOURCE) return vault.provider
        if (isVolumeSource(id)) {
            // Right after a cold start the first scan may still be running; a mounted drive must not look unplugged.
            volumes.ensureLoaded()
            return volumes.provider(id)
                ?: throw StorageException(StorageError.NOT_FOUND, "이동식 저장소가 연결되어 있지 않습니다. USB를 다시 연결해 주세요.")
        }
        val profile = connections.profiles.first().firstOrNull { it.id == id }
            ?: throw StorageException(StorageError.NOT_FOUND, "저장소 연결을 찾을 수 없습니다.")
        // SMB and SFTP keep a logged-in session, so one provider per saved profile version is reused. WebDAV is reused too:
        // building one decrypts the password through the keystore, which every thumbnail, stat and read would repeat.
        synchronized(sessions) { sessions[id]?.takeIf { it.first == profile }?.let { return it.second } }
        val created = connect(id, profile.url, profile.username, connections.password(profile))
        val replaced = synchronized(sessions) {
            sessions[id]?.takeIf { it.first == profile }?.let { (created as? java.io.Closeable)?.close(); return it.second }
            sessions.put(id, profile to created)
        }
        (replaced?.second as? java.io.Closeable)?.let { runCatching { it.close() } }
        return created
    }
    private val sessions = HashMap<String, Pair<ConnectionProfile, StorageProvider>>()

    /** Closes and forgets a cached remote provider when its profile is removed or replaced. */
    fun evict(sourceId: String) {
        val removed = synchronized(sessions) { sessions.remove(sourceId) }
        (removed?.second as? java.io.Closeable)?.let { runCatching { it.close() } }
    }

    /** A provider for an address and account, without saving anything; used by the connection check too. */
    fun connect(id: String, url: String, username: String, password: String): StorageProvider = when (Protocol.of(url)) {
        Protocol.WEBDAV -> WebDavProvider(id, url, username, password)
        Protocol.SMB -> SmbProvider(id, url, username, password)
        Protocol.SFTP -> SftpProvider(id, url, username, password, connections)
    }
    suspend fun writer(id: String): WritableStorageProvider = provider(id) as? WritableStorageProvider
        ?: throw StorageException(StorageError.UNSUPPORTED, "이 저장소는 읽기 전용입니다.")
}
