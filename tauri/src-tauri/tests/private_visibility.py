"""Run with dbus-run-session -- python3 tests/private_visibility.py TEST_BINARY."""
import json, os, socket, subprocess, sys, tempfile, threading, time
from pathlib import Path
import dbus, dbus.service
from dbus.mainloop.glib import DBusGMainLoop
from gi.repository import GLib

DBusGMainLoop(set_as_default=True)
address = os.environ['DBUS_SESSION_BUS_ADDRESS']
assert address.startswith('unix:path=/tmp/')
bus = dbus.SessionBus()
login = 'org.freedesktop.login1'
owners = [dbus.service.BusName(n, bus) for n in (login,'org.freedesktop.Notifications')]
rows = []
closed = []
mode = 'open'

class Login(dbus.service.Object):
    @dbus.service.method(login+'.Manager', in_signature='s', out_signature='o')
    def GetSession(self, session):
        if mode == 'error':
            raise dbus.DBusException('unavailable')
        return '/org/freedesktop/login1'

    @dbus.service.method('org.freedesktop.DBus.Properties', in_signature='ss', out_signature='v')
    def Get(self, interface, field):
        assert field == 'LockedHint'
        return dbus.Boolean(mode in ('locked','reject','expired'))

class Notices(dbus.service.Object):
    @dbus.service.method('org.freedesktop.Notifications',in_signature='susssasa{sv}i',out_signature='u')
    def Notify(self, app, old, icon, title, body, actions, hints, timeout):
        if mode == 'reject':
            raise dbus.DBusException('replacement failed')
        rows.append((int(old),'Secret' in body,'dismiss' in actions))
        return 42 if mode == 'expired' else 41

    @dbus.service.method('org.freedesktop.Notifications',in_signature='u',out_signature='')
    def CloseNotification(self, old):
        closed.append(int(old))
        if len(closed) == 1:
            raise dbus.DBusException('temporary failure')

services = [Login(bus,'/org/freedesktop/login1'), Notices(bus,'/org/freedesktop/Notifications')]
threading.Thread(target=GLib.MainLoop().run,daemon=True).start()

def serve(server, shell):
    while True:
        conn,_ = server.accept()
        with conn:
            try:
                while conn.recv(64):
                    if shell:
                        if mode == 'loss':
                            break
                        if mode == 'slow':
                            time.sleep(.5)
                        conn.sendall(b'0' if mode == 'secure' else b'1')
                    else:
                        conn.sendall(json.dumps({'locked': mode == 'compositor'}).encode())
                        break
            except OSError:
                pass

with tempfile.TemporaryDirectory() as tmp:
    root = Path(tmp)/'hypr/test'
    root.mkdir(parents=True)
    for filename in ('privacy.sock','.socket.sock'):
        sock = socket.socket(socket.AF_UNIX)
        sock.bind(str(root/filename))
        sock.listen()
        threading.Thread(target=serve,args=(sock,filename=='privacy.sock'),daemon=True).start()
    env = dict(os.environ,DBUS_SYSTEM_BUS_ADDRESS=address,XDG_RUNTIME_DIR=tmp,
               HYPRLAND_INSTANCE_SIGNATURE='test',XDG_CURRENT_DESKTOP='Hyprland',XDG_SESSION_ID='test')
    p = subprocess.Popen([sys.argv[1],'--ignored','visibility_fixture','--nocapture'],
                         stdin=subprocess.PIPE,stdout=subprocess.PIPE,text=True,env=env)
    for mode in ('open','secure','open','compositor','locked','error','loss','open','slow','open'):
        print(mode,file=p.stdin,flush=True)
        while True:
            line=p.stdout.readline()
            assert line, mode
            if 'delivered' in line:
                break
        assert rows[-1] == (41 if len(rows)>1 else 0,mode=='open',mode=='open'), (mode,rows)
        print(mode, 'OK')
    p.stdin.close()
    assert p.wait(timeout=5)==0 and len(rows)==10

    def await_event(ready):
        deadline = time.monotonic()+4
        while not ready() and time.monotonic()<deadline:
            time.sleep(.025)
        assert ready(), (mode, rows, closed)

    for failure, target in [('reject',41), ('expired',42)]:
        mode = 'open'
        rows.clear()
        closed.clear()
        with subprocess.Popen([sys.argv[1],'--ignored','periodic_fixture'],env=env) as watcher:
            try:
                await_event(lambda:len(rows)==1)
                mode = 'locked'
                await_event(lambda:len(rows)==2)
                mode = 'open'
                await_event(lambda:len(rows)==3)
                assert rows==[(0,True,True),(41,False,False),(41,True,True)]
                mode = failure
                await_event(lambda:len(closed)==2)
                assert closed==[target,target]
                assert watcher.wait(timeout=3)==0
                print('periodic replacement, redaction, unlock and close retry',failure,'OK')
            finally:
                if watcher.poll() is None:
                    watcher.terminate()
