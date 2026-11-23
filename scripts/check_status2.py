import subprocess, time

adb = r'C:\Users\2512190\AppData\Local\Android\Sdk\platform-tools\adb.exe'

time.sleep(2)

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
                    state_hex = parts[3]
                    state_map = {'0A':'LISTEN','01':'ESTABLISHED','06':'TIME_WAIT','02':'SYN_SENT','03':'SYN_RECV'}
                    state = state_map.get(state_hex, state_hex)
                    print(f'  {proto}: local={local} state={state} uid={uid}')
                    found = True
if not found:
    print("  NOT LISTENING on 8080!")

print("\n=== Network Interfaces (IPv4) ===")
r = subprocess.run([adb, 'shell', 'ip -4 addr'], capture_output=True, text=True, timeout=10)
print(r.stdout)

print("\n=== ALL logs from TeslaCast (PID-based) ===")
r = subprocess.run([adb,'shell','pidof','com.teslacast.app'],capture_output=True,text=True,timeout=10)
pid = r.stdout.strip()
print(f"PID: {pid}")

r = subprocess.run([adb, 'logcat', '-d', '-t', '1000'], capture_output=True, text=True, timeout=10)
lines = r.stdout.split('\n')
app_lines = []
for l in lines:
    if pid and pid in l:
        app_lines.append(l)
    elif 'TC-' in l or 'NanoHTTPD' in l or 'NanoWSD' in l or 'keystore' in l.lower() or 'ssl' in l.lower() and 'setup' in l.lower():
        app_lines.append(l)

if not app_lines:
    print("(no filtered logs, showing all logcat lines with tesla/cast/server/ssl keywords)")
    for l in lines:
        low = l.lower()
        if any(k in low for k in ['teslacast','tc-server','tc-cast','nanohttp','ssl setup','keystore','https server','server started','failed to start','duckdns','webserver','screencapture','mediaproj','cast service','action_start','filelog']):
            if 'gms' not in low and 'google.android.gms' not in low:
                print(l)
else:
    for l in app_lines[-200:]:
        print(l)
