import subprocess

adb = r'C:\Users\2512190\AppData\Local\Android\Sdk\platform-tools\adb.exe'

# Dump ALL logs from PID 27767
print("=== ALL logs from TeslaCast PID 27767 ===")
r = subprocess.run([adb, 'logcat', '-d', '--pid=27767'], capture_output=True, text=True, timeout=10)
print(r.stdout[-5000:] if len(r.stdout) > 5000 else r.stdout)

# Also check for WebServerService, CastService
print("\n=== Search all logs for service-related ===")
r = subprocess.run([adb, 'logcat', '-d', '-t', '1000'], capture_output=True, text=True, timeout=10)
for l in r.stdout.split('\n'):
    low = l.lower()
    if '27767' in l or ('com.teslacast' in l) or 'webserverservice' in low or 'castservice' in low or 'screensharing' in low or 'foregroundservice' in low:
        print(l)
