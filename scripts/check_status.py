import subprocess, sys

adb = r'C:\Users\2512190\AppData\Local\Android\Sdk\platform-tools\adb.exe'

# 1. Check port 8080 (hex 1F90) on tcp and tcp6
print("=== Port 8080 (1F90) listening status ===")
found = False
for proto in ['tcp', 'tcp6']:
    r = subprocess.run([adb, 'shell', f'cat /proc/net/{proto}'], capture_output=True, text=True, timeout=10)
    for l in r.stdout.split('\n'):
        parts = l.strip().split()
        if len(parts) >= 4:
            local = parts[1]
            if ':' in local:
                addr, port = local.rsplit(':', 1)
                if port.upper() == '1F90':
                    uid = parts[7] if len(parts) > 7 else '?'
                    print(f'  {proto}: local={local} state={parts[3]} uid={uid}')
                    found = True
if not found:
    print("  NOT LISTENING on 8080!")

# 2. Check network interfaces
print("\n=== Network Interfaces ===")
r = subprocess.run([adb, 'shell', 'ip -4 addr'], capture_output=True, text=True, timeout=10)
print(r.stdout)

# 3. ss -tlnp
print("=== ss -tlnp (listening TCP ports) ===")
r = subprocess.run([adb, 'shell', 'ss -tlnp'], capture_output=True, text=True, timeout=10)
if '8080' in r.stdout:
    for l in r.stdout.split('\n'):
        if '8080' in l:
            print(l)
else:
    print("  8080 not in ss output")
    print(r.stdout[:2000])

# 4. Check process
print("\n=== TeslaCast Process ===")
r = subprocess.run([adb, 'shell', 'ps -A | grep teslacast'], capture_output=True, text=True, timeout=10)
print(r.stdout if r.stdout.strip() else "  Process not found!")

# 5. Logcat
print("\n=== Recent Logs (TeslaCast + errors) ===")
r = subprocess.run([adb, 'logcat', '-d', '-t', '500'], capture_output=True, text=True, timeout=10)
keywords = ['teslacast','nanohttp','keystore','mediaprojection','cast server','httpserver',
            '8080','duckdns','screencap','encoder','virtualdisplay','server started',
            'fatal exception','runtimeexception','ioexception','sslserversocket',
            'webserverservice','web server','certificate','handshake']
for l in r.stdout.split('\n'):
    low = l.lower()
    if any(k in low for k in keywords):
        if 'gms' not in low and 'google.android' not in low:
            print(l)
