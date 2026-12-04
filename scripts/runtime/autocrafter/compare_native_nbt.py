"""Observe complete typed native item data; only compound-entry ordering is unordered.

This module never rewrites a world, item, PDC value or production input.
"""
from __future__ import annotations
import base64,gzip,hashlib,io,json,struct,sys
from pathlib import Path

def decode(encoded):
    raw=base64.b64decode(encoded) if isinstance(encoded,str) else encoded
    data=gzip.decompress(raw) if raw[:2]==b'\x1f\x8b' else raw
    src=io.BytesIO(data)
    def read(n):
        value=src.read(n)
        if len(value)!=n:raise ValueError('Truncated NBT')
        return value
    def integer(fmt):return struct.unpack('>'+fmt,read(struct.calcsize('>'+fmt)))[0]
    def name():return read(integer('H')).decode('utf-8')
    def value(tag):
        if tag==1:return {'type':'BYTE','value':integer('b')}
        if tag==2:return {'type':'SHORT','value':integer('h')}
        if tag==3:return {'type':'INT','value':integer('i')}
        if tag==4:return {'type':'LONG','value':integer('q')}
        if tag==5:return {'type':'FLOAT','bits':read(4).hex()}
        if tag==6:return {'type':'DOUBLE','bits':read(8).hex()}
        if tag==7:
            n=integer('i')
            if n<0:raise ValueError('Negative byte array')
            return {'type':'BYTE_ARRAY','value':read(n).hex()}
        if tag==8:return {'type':'STRING','value':name()}
        if tag==9:
            kind=integer('B');n=integer('i')
            if n<0:raise ValueError('Negative list')
            return {'type':'LIST','element_tag':kind,'values':[value(kind) for _ in range(n)]}
        if tag==10:
            entries={}
            while True:
                kind=integer('B')
                if kind==0:break
                key=name()
                if key in entries:raise ValueError('Duplicate compound key '+key)
                entries[key]=value(kind)
            return {'type':'COMPOUND','entries':entries}
        if tag in (11,12):
            n=integer('i')
            if n<0:raise ValueError('Negative numeric array')
            return {'type':'INT_ARRAY' if tag==11 else 'LONG_ARRAY','values':[integer('i' if tag==11 else 'q') for _ in range(n)]}
        raise ValueError('Unexpected NBT tag '+str(tag))
    kind=integer('B');root_name=name();tree={'root_tag':kind,'root_name':root_name,'value':value(kind)}
    if src.read():raise ValueError('Trailing NBT bytes')
    return raw,data,tree

def differing(a,b,path='$'):
    if type(a)!=type(b):return [{'path':path,'source':a,'imported':b}]
    if isinstance(a,dict):
        out=[]
        for k in sorted(set(a)|set(b)):
            if k not in a or k not in b:out.append({'path':path+'.'+k,'source':a.get(k),'imported':b.get(k)})
            else:out+=differing(a[k],b[k],path+'.'+k)
        return out
    if isinstance(a,list):
        if len(a)!=len(b):return [{'path':path,'source_length':len(a),'imported_length':len(b)}]
        return [d for i,(x,y) in enumerate(zip(a,b)) for d in differing(x,y,f'{path}[{i}]')]
    return [] if a==b else [{'path':path,'source':a,'imported':b}]

def compare(source,imported):
    ar,ad,a=decode(source);br,bd,b=decode(imported)
    canon=lambda x:json.dumps(x,sort_keys=True,separators=(',',':')).encode()
    return {'source_bytes':len(ar),'imported_bytes':len(br),'source_sha256':hashlib.sha256(ar).hexdigest(),
            'imported_sha256':hashlib.sha256(br).hexdigest(),'compressed_bytes_equal':ar==br,'decompressed_bytes_equal':ad==bd,
            'typed_tree_equal_ignoring_compound_order_only':a==b,
            'source_typed_tree_sha256':hashlib.sha256(canon(a)).hexdigest(),'imported_typed_tree_sha256':hashlib.sha256(canon(b)).hexdigest(),
            'typed_differences':differing(a,b)}
