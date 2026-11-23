import subprocess, time, sys

adb = r'C:\Users\2512190\AppData\Local\Android\Sdk\platform-tools\adb.exe'

# Clear logcat first
subprocess.run([adb,'logcat','-c'],capture_output=True,timeout=5)
print("Logcat cleared.")
print("Now please STOP casting then START again. Monitoring for 30 seconds...")
print()

# Monitor for 30 seconds
start = time.time()
seen = set()
while time.time() - start < 30:
    r = subprocess.run([adb,'logcat','-d','-t','500'],capture_output=True,text=True,timeout=5)
    for l in r.stdout.split('\n'):
        lid = l.strip()
        if lid and lid not in seen:
            low = l.lower()
            if any(k in low for k in ['tc-server','tc-main','tc-cast','nanohttp','ssl','keystore','p12','https server','failed','exception','error','duckdns','webserverservice','screenshare','filelog','castserver','setupssl','makesecure','0.0.0.0:8080','started on','8080','action_start','onstartcommand','foregroundservice','startforeground','mediaprojection']):
                if 'gms' not in low and 'google.android.gms' not in low:
                    print(l)
                    seen.add(lid)
    time.sleep(1)
