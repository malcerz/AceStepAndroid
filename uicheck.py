import subprocess as sp, time, re, base64
P='pl.malcerz.acestep'
def a(*c, **k): return sp.run(['adb',*c],capture_output=True,text=True,**k).stdout
def sh(c): return a('shell',c)
n=0
def shot(name):
    global n; n+=1
    open('s.png','wb').write(sp.run(['adb','exec-out','screencap','-p'],capture_output=True).stdout)
    sp.run('convert s.png -resize 420x -quality 55 s.jpg',shell=True)
    b=base64.b64encode(open('s.jpg','rb').read()).decode()
    for i in range(0,len(b),4000): print(f'SHOT|{n:02d}-{name}|{i//4000:03d}|{b[i:i+4000]}',flush=True)
def tap(t, last=False):
    for _ in range(6):
        sh('uiautomator dump /sdcard/u.xml'); x=sh('cat /sdcard/u.xml')
        m=re.findall(r'(?:text|content-desc)="'+re.escape(t)+r'"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',x)
        if m:
            b=list(map(int,m[-1 if last else 0])); sh(f'input tap {(b[0]+b[2])//2} {(b[1]+b[3])//2}'); time.sleep(2); return True
        time.sleep(1)
    print('NIE ZNALEZIONO',t); return False
print(a('install','-g','AceStepAndroid.apk')); a('root'); time.sleep(4); sh('settings put global hide_error_dialogs 1'); sh('am crash com.google.android.apps.nexuslauncher'); tap('Close app')
sh(f'am start -W -n {P}/.MainActivity'); time.sleep(8); shot('start')
tap('Modele'); shot('modele')
D=f'/data/data/{P}/files'
sh(f'am force-stop {P}')
for f in ['Qwen3-Embedding-0.6B-Q8_0','acestep-5Hz-lm-0.6B-Q8_0','acestep-v15-turbo-Q8_0','vae-BF16']: print(a('push',f'm/{f}.gguf',f'{D}/models/'))
open('p.xml','w').write("""<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map><string name="backend">CPU</string><boolean name="simple" value="false" /><boolean name="largeLm" value="false" /><int name="duration" value="10" />
<string name="caption">energetic rock, female vocals, electric guitars</string><string name="lyrics">[Verse]\nJade przez miasto, swiatla w oczach mam</string></map>""")
sh(f'mkdir -p /data/data/{P}/shared_prefs'); a('push','p.xml',f'/data/data/{P}/shared_prefs/settings.xml')
sh(f'chown -R $(stat -c %u:%g /data/data/{P}/files) /data/data/{P}/files /data/data/{P}/shared_prefs; restorecon -R /data/data/{P}')
sh(f'am start -W -n {P}/.MainActivity'); time.sleep(6)
tap('Generuj'); time.sleep(9); shot('postep')
t=time.time()
while time.time()-t<120:
    time.sleep(15)
    if '.json' in sh(f'ls {D}/songs') or 'pl.malcerz.acestep:engine' not in sh('ps -A -o NAME'): break
print('CZAS',int(time.time()-t)); time.sleep(3); shot('po')
print('PLIKI',sh(f'ls -l {D}/songs; cat {D}/songs/*.json'))
if tap('Odtwórz'): shot('gra')
if tap('Więcej'): tap('Zapisz w Muzyce'); time.sleep(2); shot('zapis'); print('MUZYKA',sh('ls -l /sdcard/Music/AceStep'))
tap('Piosenki'); tap('Więcej'); tap('Tekst i szczegóły'); shot('szczegoly')
tap('Zamknij'); tap('Twórz'); tap('Z opisu'); shot('opis'); tap('Generuj'); time.sleep(6); tap('Anuluj'); time.sleep(14); shot('anulowane')
print('ENGINELOG\n'+sh(f'grep -v searching {D}/logs/engine.log')[-7000:])
print('CRASH\n'+a('logcat','-d','-b','crash')[-6000:])
