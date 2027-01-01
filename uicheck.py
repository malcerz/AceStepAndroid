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
print(a('install','-g','AceStepAndroid.apk')); a('root'); time.sleep(4)
sh(f'am start -W -n {P}/.MainActivity'); time.sleep(8); shot('start')
tap('Modele'); shot('modele')
D=f'/data/data/{P}/files/models'
for f,s in {'Qwen3-Embedding-0.6B-Q8_0.gguf':784144960,'acestep-5Hz-lm-0.6B-Q8_0.gguf':709846656,'acestep-v15-turbo-Q8_0.gguf':2549528000,'vae-BF16.gguf':337420928}.items(): sh(f'truncate -s {s} {D}/{f}')
sh(f'chown -R $(stat -c %u:%g /data/data/{P}/files) {D}; restorecon -R {D}')
sh(f'''echo '{{"id":"t1","title":"Pogodny rock o rowerze","prompt":"rock","caption":"Upbeat rock","lyrics":"[Verse] test","keyscale":"C major","language":"pl","bpm":120,"seed":5,"duration":60,"backend":"HTP0","generationSeconds":45,"createdAt":1}}' > /data/data/{P}/files/songs/t1.json; head -c 1920044 /dev/zero > /data/data/{P}/files/songs/t1.wav; chown -R $(stat -c %u:%g /data/data/{P}/files) /data/data/{P}/files/songs; restorecon -R /data/data/{P}/files/songs''')
sh(f'am force-stop {P}'); sh(f'am start -W -n {P}/.MainActivity'); time.sleep(5)
tap('Własny tekst'); shot('wlasny'); tap('Z opisu'); tap('Więcej ustawień'); sh('input swipe 500 1500 500 500 300'); time.sleep(1); shot('wiecej')
sh('input swipe 500 600 500 1800 300'); time.sleep(1)
x=sh('uiautomator dump /sdcard/u.xml; cat /sdcard/u.xml'); m=re.search(r'EditText"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',x)
if m: b=list(map(int,m.groups())); sh(f'input tap {(b[0]+b[2])//2} {(b[1]+b[3])//2}'); sh('input text rock'); sh('input keyevent 4'); time.sleep(1)
tap('Generuj'); shot('po_generuj'); time.sleep(12); shot('blad')
print('ENGINELOG\n'+sh(f'cat /data/data/{P}/files/logs/engine.log')[-5000:])
tap('Zamknij'); tap('Piosenki'); shot('piosenki'); tap('Więcej'); shot('menu')
sh('input keyevent 4'); tap('Modele'); shot('modele_gotowe')
print('CRASH\n'+a('logcat','-d','-b','crash')[-5000:])
print('LOGCAT\n'+sp.run("adb logcat -d | grep -iE 'acestep|EngineService' | tail -40",shell=True,capture_output=True,text=True).stdout[-6000:])
