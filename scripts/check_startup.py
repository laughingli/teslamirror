import subprocess

adb = r'C:\Users\2512190\AppData\Local\Android\Sdk\platform-tools\adb.exe'

# Get all logs from the TeslaCast PID
r = subprocess.run([adb, 'logcat', '-d', '--pid=27767'], capture_output=True, text=True, timeout=10)
lines = r.stdout.split('\n')
print(f"Total log lines: {len(lines)}")
print("\n=== First 100 lines (startup) ===")
for l in lines[:100]:
    print(l)
