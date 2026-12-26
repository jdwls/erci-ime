#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""M20：在 M18 lexicon.bin 基础上并入 chinese-xinhua 的 ci.json 词条（MIT）。
只收纯 CJK 2..10 字、旧词库没有的词；拼音优先用旧词库词级拼音，否则逐字首读回退；频率记 2。
写回前留备份 lexicon_m18.bin；输出计数与 SHA，不联网。
"""
import json, os, struct, sys, hashlib, unicodedata
HERE=os.path.dirname(os.path.abspath(__file__)); ROOT=os.path.dirname(HERE)
OUT=os.path.join(ROOT,'app-mobile/src/main/assets/lexicon.bin'); OLD=os.path.join(HERE,'raw-m20/lexicon_m18.bin'); CII=os.path.join(HERE,'raw-m20/xinhua_ci.json')
RAW=os.path.join(HERE,'raw/pinyin_data.txt')

def norm_first(val):
    val=val.split(',')[0].strip(); out=[]
    for c in val.lower():
        if c=='ü': out.append('v'); continue
        dec=unicodedata.normalize('NFD',c); base,marks=dec[0],dec[1:]
        if base=='u' and '\u0308' in marks: out.append('v')
        elif 'a'<=base<='z': out.append(base)
        else: return None
    return ''.join(out)

def main():
    data=open(OLD,'rb').read(); assert data[:4]==b'ERCI'; ver,count=struct.unpack_from('<HI',data,4); off=10
    entries=[]; word_py={}; single={}
    for _ in range(count):
        plen=data[off]; off+=1; py=data[off:off+plen].decode(); off+=plen
        wlen=data[off]; off+=1; w=data[off:off+wlen].decode('utf-8'); off+=wlen
        f=struct.unpack_from('<I',data,off)[0]; off+=4
        entries.append((py,w,f)); word_py.setdefault(w,py)
        if len(w)==1: single[w]=py
    # 单字全量读音以 pinyin_data 为准（旧词库只保留一个高频字拼音，不够覆盖新词用字）。
    for line in open(RAW,encoding='utf-8'):
        line=line.rstrip('\n')
        if not line or line.startswith('#') or ':' not in line: continue
        a,b=line.split(':',1); a=a.strip()
        if not a.startswith('U+'): continue
        try: ch=chr(int(a[2:],16))
        except ValueError: continue
        val=b.split('#',1)[0].strip()
        if not val: continue
        py=norm_first(val)
        if py: single.setdefault(ch,py)
    existing=set(word_py)
    raw=json.load(open(CII,encoding='utf-8-sig'))
    added={}; bad=0; dup=0; skip_len=0
    for item in raw:
        w=item.get('ci','').strip()
        if not (2<=len(w)<=10) or not all('\u4e00'<=c<='\u9fff' for c in w): skip_len+=1; continue
        if w in existing or w in added: dup+=1; continue
        py=word_py.get(w) or ''.join(single.get(c,'') for c in w)
        if not py or len(py)>64: bad+=1; continue
        added[w]=py
    for w,py in added.items(): entries.append((py,w,2))
    entries.sort(key=lambda e:(e[0],-e[2],e[1]))
    buf=bytearray(b'ERCI')+struct.pack('<HI',ver,len(entries))
    for py,w,f in entries:
        pb=py.encode('ascii'); wb=w.encode('utf-8'); assert 1<=len(pb)<=64 and 1<=len(wb)<=255
        buf.append(len(pb)); buf+=pb; buf.append(len(wb)); buf+=wb; buf+=struct.pack('<I',f)
    # 输出写到 staging，供验收后手动替换/或这里直接替换；这里直接写回并保存旧版备份。
    open(OUT,'wb').write(bytes(buf)); open(OUT,'rb')
    print('old=%d xinhua_items=%d added=%d dup=%d bad_pinyin=%d skip_len=%d new_total=%d bytes=%d sha256=%s'%(count,len(raw),len(added),dup,bad,skip_len,len(entries),len(buf),hashlib.sha256(buf).hexdigest()))
    samples=sorted(added.items(), key=lambda kv:-len(kv[0]))[:10]; print('samples',samples)
if __name__=='__main__': main()
