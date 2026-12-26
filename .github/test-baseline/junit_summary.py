# Prints one line per JUnit test case: TC<TAB>class<TAB>name<TAB>seconds<TAB>status
import glob, sys, xml.etree.ElementTree as ET
total = 0.0
for path in sorted(glob.glob(sys.argv[1] + "/*.xml")):
    root = ET.parse(path).getroot()
    for case in root.iter("testcase"):
        t = float(case.get("time") or 0)
        total += t
        status = "pass"
        for tag in ("failure", "error"):
            el = case.find(tag)
            if el is not None:
                status = tag + ":" + (el.get("message") or "")[:160].replace("\n", " ").replace("\t", " ")
        if case.find("skipped") is not None:
            status = "skipped"
        print("TC\t%s\t%s\t%.3f\t%s" % (case.get("classname"), case.get("name"), t, status))
print("TOTAL_TEST_SECONDS\t%.3f" % total)
