import subprocess as sp,sqlite3,time,os,re,sys,glob
N='app.mihon.ai'; os.makedirs('out',exist_ok=True)
def sh(c,**k): return sp.run(['adb','shell',c],capture_output=True,text=True,errors='replace',**k).stdout
def adb(*a): r=sp.run(['adb',*a],capture_output=True,text=True,errors='replace'); return r.stdout+r.stderr
def shot(n): open(f'out/{n}.png','wb').write(sp.run(['adb','exec-out','screencap','-p'],capture_output=True).stdout)
def log(): return adb('logcat','-d','-v','time')
def ours(): return [l for l in log().splitlines() if re.search(r'MihonAI|FATAL|AndroidRuntime|ANR in',l)]
print(adb('root')); time.sleep(3); adb('wait-for-device'); sh('settings put secure immersive_mode_confirmations confirmed; settings put global window_animation_scale 0; settings put global transition_animation_scale 0; settings put system screen_off_timeout 1800000')
print(adb('install',glob.glob('apk/*.apk')[0])); sh(f'pm grant {N} android.permission.POST_NOTIFICATIONS')
sh(f'cmd locale set-app-locales {N} --user 0 --locales zh-Hant-TW')
sh(f'am start -n {N}/eu.kanade.tachiyomi.ui.main.MainActivity'); time.sleep(15); shot('00-start'); sh(f'am force-stop {N}')
D=f'/data/data/{N}'; X=f'/data/media/0/Android/data/{N}/files'; U=sh(f'stat -c %u {D}').strip(); print('uid',U, sh(f'ls {D}/databases {D}/shared_prefs'))
# 資料庫：一部漫畫、兩話
for s in ('','-wal','-shm'): adb('pull',f'{D}/databases/tachiyomi.db{s}',f'db{s}')
db=sqlite3.connect('db')
def insert(table,**v):
    cols={c[1]:c for c in db.execute(f'pragma table_info({table})')}
    for n,c in cols.items():
        if n not in v and c[3] and c[4] is None and not c[5]: v[n]=b'{}' if 'BLOB' in c[2].upper() else '' if 'TEXT' in c[2].upper() else 0
    v={k:x for k,x in v.items() if k in cols}
    db.execute(f"insert into {table}({','.join(v)}) values({','.join('?'*len(v))})",list(v.values()))
print([t[0] for t in db.execute("select name from sqlite_master where type='table'")])
insert('manga',id=1,source_id=990001,remote_url='/m1',remote_title='テスト漫画',user_favorite_at=1735500000000,state_initialized=1)
for i in (1,2): insert('chapter',id=i,manga_id=1,remote_url=f'/c{i}',remote_name=f'第{i}話',remote_chapter_number=float(i),remote_order=2-i)
db.commit(); db.execute('pragma wal_checkpoint(truncate)'); db.close()
sh(f'rm {D}/databases/tachiyomi.db*'); print(adb('push','db',f'{D}/databases/tachiyomi.db'))
# 圖片、模型
dl=f'{X}/Mihon/downloads/990001/テスト漫画'; sh(f"mkdir -p '{dl}/第1話' '{dl}/第2話' {X}/ai-models")
for i,f in enumerate(['bj010','bj145','bj160','bj170']): adb('push',f'pages/{f}-web.jpg',f'{dl}/第1話/{i+1:03}.jpg')
for i,f in enumerate(['bj195']): adb('push',f'pages/{f}-web.jpg',f'{dl}/第2話/{i+1:03}.jpg')
for f in glob.glob('m/*'): adb('push',f,f'{X}/ai-models/')
def prefs(name,body): open('p.xml','w').write("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n"+body+'\n</map>\n'); adb('push','p.xml',f'{D}/shared_prefs/{name}.xml')
old=sh(f'cat {D}/shared_prefs/{N}_preferences.xml'); inner=(re.search(r'<map>(.*)</map>',old,re.S) or ['',''])[1]
inner=re.sub(r'.*__APP_STATE_(storage_dir|onboarding_complete).*\n','',inner)
prefs(f'{N}_preferences',inner+f'<string name="__APP_STATE_storage_dir">file:///storage/emulated/0/Android/data/{N}/files/Mihon</string><boolean name="__APP_STATE_onboarding_complete" value="true" />')
prefs('mihonai_translation','<boolean name="enabled" value="true" /><string name="model">plamo-3-translate-0.8b</string><string name="ocr">ml-kit</string><int name="pages_ahead" value="2" />')
own=f'chown -R {U}:{U} {D}/databases {D}/shared_prefs; restorecon -R {D}; chown -R {U}:ext_data_rw /data/media/0/Android/data/{N}; chmod -R 775 /data/media/0/Android/data/{N}'
print(sh(own),sh(f'ls -lR {X} | head -40'))
def read(ch): sh(f'am start -n {N}/eu.kanade.tachiyomi.ui.reader.ReaderActivity --el manga 1 --el chapter {ch}')
def nxt(): sh('input keyevent 93')
def prv(): sh('input keyevent 92')
def done(): return sh(f'ls {D}/files/ai-translation 2>/dev/null').split()
def wait(cond,limit,name):
    t=time.time()
    while time.time()-t<limit:
        if cond(): break
        time.sleep(1)
    print(f'{name}: {time.time()-t:.0f} s',done().__len__()); return time.time()-t
J=lambda: sum(f.endswith('.json') for f in done()); P=lambda: sum(f.endswith('.patches') for f in done())

adb('logcat','-c'); adb('logcat','-G','16M')
def settings(n): sh(f'am start -n {N}/mihonai.app.TranslationSettingsActivity'); time.sleep(5); shot(n+'-a'); sh('input swipe 500 1900 500 900 600'); time.sleep(2); shot(n+'-b'); sh('input keyevent BACK'); time.sleep(1)
settings('0-settings')
for name,on in (('new','true'),('old','false')):
    sh(f'am force-stop {N}'); prefs('mihonai_translation',f'<boolean name="enabled" value="true" /><string name="model">plamo-3-translate-0.8b</string><string name="ocr">ml-kit</string><boolean name="reread_vertical" value="{on}" /><int name="pages_ahead" value="1" />'); print(sh(own))
    n0=J(); t0=time.time(); read(1)
    for k in range(1,5):
        wait(lambda: J()>=n0+k,150,f'{name} page {k}'); time.sleep(8); shot(f'{name}-page{k}')
        if k<4: nxt()
    wait(lambda: P()>=n0+4,120,'backgrounds'); time.sleep(4); shot(f'{name}-last'); print(name,'total %.0f s'%(time.time()-t0)); sh('input keyevent BACK'); time.sleep(1)
sh(f'am force-stop {N}'); prefs('mihonai_translation','<boolean name="enabled" value="true" /><string name="ocr">ml-kit</string><boolean name="detect_bubbles" value="false" />'); sh(own); settings('9-nobubbles')
print('\n'.join(ours())); open('out/log.txt','w').write(log())
adb('pull',f'{D}/files/ai-translation','out/results'); print(sorted(os.listdir('out/results')))
bad=[l for l in open('out/log.txt',errors='replace') if re.search(r'FATAL EXCEPTION|ANR in app.mihon|SIGSEGV|SIGABRT',l)]
print('crashes:',len(bad),bad[:5]); sys.exit(bool(bad))
