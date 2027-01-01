#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Deterministic offline probe of ERCI-NG1 + built-in exact-pinyin candidates.

Not an accuracy benchmark: prints concrete candidate-order examples and explains when
the conservative all-candidates-known rule intentionally skips reranking.
"""
import argparse, math, mmap, struct, os

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
MAGIC = b"ERCI-NG1"
HEADER = struct.Struct("<8sIIIIQIIIIIIIIQ")

class Model:
    def __init__(self, path):
        self.f = open(path, "rb")
        self.m = mmap.mmap(self.f.fileno(), 0, access=mmap.ACCESS_READ)
        a = HEADER.unpack_from(self.m, 0)
        (magic, ver, hb, self.V, flags, self.total, vocab_off, vb, self.uni_off, self.fol_off,
         self.bg_off, self.bg_n, self.tri_off, self.tri_n, self.file_bytes) = a
        assert magic == MAGIC and ver == 1 and hb == 128 and len(self.m) == self.file_bytes <= 80_000_000
        self.vocab = {}
        p = vocab_off; end = vocab_off + vb
        for i in range(self.V):
            n = struct.unpack_from("<H", self.m, p)[0]; p += 2
            w = bytes(self.m[p:p+n]).decode("utf-8"); p += n
            assert w not in self.vocab; self.vocab[w] = i
        assert p == end
        self.uni = struct.unpack_from(f"<{self.V}I", self.m, self.uni_off)
        self.follow = struct.unpack_from(f"<{self.V}I", self.m, self.fol_off)
    def bi(self, a, b):
        key = (a << 16) | b; lo, hi = 0, self.bg_n
        while lo < hi:
            mid = (lo+hi)//2; got = struct.unpack_from("<I", self.m, self.bg_off + mid*8)[0]
            if got < key: lo = mid+1
            else: hi = mid
        if lo < self.bg_n and struct.unpack_from("<I", self.m, self.bg_off+lo*8)[0] == key:
            return struct.unpack_from("<I", self.m, self.bg_off+lo*8+4)[0]
        return 0
    def tri(self, a, b, c):
        key = (a << 32) | (b << 16) | c; lo, hi = 0, self.tri_n
        while lo < hi:
            mid=(lo+hi)//2; got=struct.unpack_from("<Q", self.m, self.tri_off+mid*10)[0]
            if got < key: lo=mid+1
            else: hi=mid
        if lo < self.tri_n and struct.unpack_from("<Q", self.m, self.tri_off+lo*10)[0] == key:
            return struct.unpack_from("<H", self.m, self.tri_off+lo*10+8)[0]
        return 0
    def logp(self, word, prev):
        wid = self.vocab.get(word)
        if wid is None: return None
        p1 = self.uni[wid] / self.total
        if not prev or prev[-1] not in self.vocab: return math.log(max(p1, 1e-12))
        a = self.vocab[prev[-1]]; c2=self.bi(a,wid); f=self.follow[a]; p2=(c2/f if f and c2 else 0.0)
        if len(prev)>=2 and prev[-2] in self.vocab:
            z=self.vocab[prev[-2]]; den=self.bi(z,a); c3=self.tri(z,a,wid)
            if den and c3: return math.log(.60*(c3/den)+.25*p2+.15*p1)
        if p2: return math.log(.75*p2+.25*p1)
        return math.log(max(p1,1e-12))

def read_exact_index(path):
    raw = read_binary(path); n=struct.unpack_from("<I",raw,6)[0]; p=10; idx={}
    for _ in range(n):
        pl=raw[p]; p+=1; py=raw[p:p+pl].decode("ascii"); p+=pl
        wl=raw[p]; p+=1; w=raw[p:p+wl].decode("utf-8"); p+=wl
        fr=struct.unpack_from("<I",raw,p)[0]; p+=4
        idx.setdefault(py,{})[w]=max(fr, idx.get(py,{}).get(w,0))
    return idx

def read_binary(path):
    with open(path,"rb") as f: return f.read()

def main():
    ap=argparse.ArgumentParser(); ap.add_argument("--model",default=os.path.join(ROOT,"build","context-zh-v1.erng")); ap.add_argument("--lexicon",default=os.path.join(ROOT,"app-mobile","src","main","assets","lexicon.bin")); args=ap.parse_args()
    m=Model(args.model); idx=read_exact_index(args.lexicon)
    cases=[("我们","yiqi"),("明天","hui"),("今天","hui"),("工","zuo"),("工作","shishi"),("处理","shuju"),("今天","tian"),("明天","tian")]; print(f"model bytes={m.file_bytes} vocab={m.V} tokens={m.total}")
    for prev,py in cases:
        words=sorted(idx.get(py,{}).items(), key=lambda kv:(-kv[1],kv[0]))[:10]
        if not words: continue
        print(f"\ncontext={prev!r} pinyin={py}"); raw=[]; ranked=[]
        missing=[]
        for i,(w,f) in enumerate(words):
            lp=m.logp(w,[prev]); raw.append((w,lp))
            if lp is None: missing.append(w)
        can = prev in m.vocab and len([1 for w,lp in raw if lp is not None]) >= 2
        # Mirrors production: known candidates reorder only in their original slots; OOV stays put.
        if can:
            known = [(i, w, math.log(words[i][1]) + 0.60*lp, lp) for i,(w,lp) in enumerate(raw) if lp is not None]
            ordered = sorted(known, key=lambda t:(-t[2],t[0]))
            slots = [t[0] for t in known]; out = list(raw); detail = [None]*len(raw)
            for slot, item in zip(slots, ordered):
                out[slot] = (item[1], item[3]); detail[slot] = item[2]
        else:
            out = raw; detail = [None]*len(raw)
        print("  static:", " > ".join(f"{w}(freq={f})" for w,f in words[:8]))
        print("  model: ", " > ".join(f"{w}({('NA' if lp is None else '%.2f'%lp)})" + ("" if score is None else f"[score={score:.2f}]") for (w,lp),score in zip(out[:8],detail[:8])), " [reranked]" if can else " [unchanged: OOV context or <2 known candidates]")
if __name__=="__main__": main()
