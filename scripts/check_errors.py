import subprocess, time

adb = r'C:\Users\2512190\AppData\Local\Android\Sdk\platform-tools\adb.exe'

# Get PID
r = subprocess.run([adb,'shell','pidof','com.teslacast.app'],capture_output=True,text=True,timeout=10)
pid = r.stdout.strip()
print(f"PID: {pid}")

# Dump ALL logcat and search for anything related to our app, especially errors
r = subprocess.run([adb, 'logcat', '-d', '-t', '2000'], capture_output=True, text=True, timeout=10)
lines = r.stdout.split('\n')

print("\n=== All lines with our PID ===")
pid_lines = [l for l in lines if pid in l]
for l in pid_lines:
    print(l)

print("\n=== FATAL EXCEPTIONS / crashes ===")
for l in lines:
    low = l.lower()
    if ('fatal' in low or 'exception' in low or 'crashed' in low or 'dying' in low or 'runtimeexception' in low) and ('tesla' in low or pid in l or 'nanohttp' in low or 'keystore' in low or 'cast' in low.lower()):
        print(l)

print("\n=== ActivityManager service start/stop ===")
for l in lines:
    if ('WebServerService' in l or 'WebServer' in l or 'com.teslacast.app' in l) and ('ActivityManager' in l or 'am_' in l or 'startService' in l or 'crash' in l.lower() or 'stop' in l.lower() or 'proc' in l.lower()):
        if pid in l or 'tesla' in l.lower():
            print(l)
