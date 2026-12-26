# Prints one line per instrumented test from `am instrument -r` logs: IT<TAB>class<TAB>method<TAB>status
import glob, os, sys
codes = {"0": "pass", "-1": "error", "-2": "failure", "-3": "ignored", "-4": "assumption"}
for path in sorted(glob.glob(sys.argv[1] + "/*.txt")):
    if path.endswith(("logcat.txt", "-stacks.txt", "-activities.txt", "-top.txt")):
        continue
    cur = {}
    seen = {}
    for line in open(path, errors="replace"):
        line = line.rstrip("\r\n")
        if line.startswith("INSTRUMENTATION_STATUS: class="):
            cur["class"] = line.split("=", 1)[1]
        elif line.startswith("INSTRUMENTATION_STATUS: test="):
            cur["test"] = line.split("=", 1)[1]
        elif line.startswith("INSTRUMENTATION_STATUS_CODE: "):
            code = line.split(": ", 1)[1]
            key = (cur.get("class", "?"), cur.get("test", "?"))
            if code == "1":
                seen.setdefault(key, "started")
                cur = {}
                continue
            else:
                seen[key] = codes.get(code, code)
            cur = {}
    for (c, t), s in seen.items():
        if s == "started":
            s = "hung"
        print("IT\t%s\t%s\t%s\t%s" % (c.rsplit(".", 1)[-1], t, s, os.path.basename(path)))
