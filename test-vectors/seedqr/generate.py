"""Regenerate seedqr-cases.json from the pinned SeedSigner checkout.

Usage: generate.py <seedsigner-checkout> <bip39-english-wordlist> [output]
The wordlist may be BIP39 english.txt or rust-bip39's src/language/english.rs.
"""
import ast, hashlib, json, re, subprocess, sys, pathlib

BIP39_ENGLISH_SHA256 = '2f5eed53a4727b4bf8880d8f3f199efc90e58503646d9ff8eff3a2ed3b24dbda'
SEEDSIGNER_COMMIT = 'e92c4ea60d36dec8a2dec978bac1100e3dbe5892'

if len(sys.argv) < 3:
    sys.exit(__doc__)
REF = pathlib.Path(sys.argv[1])
head = subprocess.run(['git', '-C', str(REF), 'rev-parse', 'HEAD'], capture_output=True, text=True, check=True).stdout.strip()
if head != SEEDSIGNER_COMMIT:
    sys.exit(f'SeedSigner checkout is at {head}, expected {SEEDSIGNER_COMMIT}')
spec = (REF/'docs/seed_qr/README.md').read_text()
wl_src = pathlib.Path(sys.argv[2]).read_text()
WL = re.findall(r'^\s*"([a-z]+)",\s*$', wl_src, re.M) or wl_src.split()
assert len(WL) == 2048 and len(set(WL)) == 2048, len(WL)
wl_sha = hashlib.sha256(('\n'.join(WL)+'\n').encode()).hexdigest()
if wl_sha != BIP39_ENGLISH_SHA256:
    sys.exit(f'wordlist sha256 {wl_sha} does not match BIP39 english.txt')
OUT = pathlib.Path(sys.argv[3]) if len(sys.argv) > 3 else pathlib.Path(__file__).with_name('seedqr-cases.json')
IDX = {w:i for i,w in enumerate(WL)}
P4 = {}
for i,w in enumerate(WL):
    k = w[:4]
    assert k not in P4, ('prefix collision', k)
    P4[k] = i

def checksum_ok(idx):
    n = len(idx); bits = ''.join(format(i,'011b') for i in idx)
    cs = n*11//33; ent_bits = bits[:len(bits)-cs]
    ent = int(ent_bits,2).to_bytes(len(ent_bits)//8,'big')
    h = format(hashlib.sha256(ent).digest()[0],'08b')
    return bits[len(bits)-cs:] == h[:cs], ent

def from_entropy(ent):
    cs = len(ent)*8//32
    bits = ''.join(format(b,'08b') for b in ent) + format(hashlib.sha256(ent).digest()[0],'08b')[:cs]
    return [int(bits[i:i+11],2) for i in range(0,len(bits),11)]

# spec test vectors 1-9
blocks = re.findall(r'# (12|24)-word seed:\n(.+?)\n\n# Standard SeedQR digit stream:\n(\d+)\n\n# CompactSeedQR bitstream:\n([01]+)\n\n# CompactSeedQR bytestream:\n(b.+?)\n```', spec)
assert len(blocks) == 9, len(blocks)
names = ['vector1','vector2','vector3','vector4','vector5','vector6','vector7_lf','vector8_cr','vector9_crlf']
pos = []; report = []
for name,(n,words,digits,bitstream,bstr) in zip(names, blocks):
    words = words.split(); n = int(n); assert len(words) == n
    idx = [IDX[w] for w in words]
    assert digits == ''.join(f'{i:04d}' for i in idx), name
    ok, ent = checksum_ok(idx); assert ok, name
    assert bitstream == ''.join(format(i,'011b') for i in idx)[:len(ent)*8], name
    bs = ast.literal_eval(bstr); assert bs == ent, name
    assert from_entropy(ent) == idx
    num = re.match(r'vector(\d)', name).group(1)
    imgs = {}
    for kind in ('standard','compact'):
        p = REF/f'docs/seed_qr/img/vector{num}_{kind}_{n}word.png'
        if p.exists(): imgs[kind] = {'path': str(p.relative_to(REF)), 'sha256': hashlib.sha256(p.read_bytes()).hexdigest()}
    src = f'docs/seed_qr/README.md Test Vector {num}'
    pos.append({'id': f'{name}-standard', 'format':'standard_seedqr', 'word_count':n, 'payload_text': digits, 'payload_hex': digits.encode().hex(), 'expected_word_indices': idx, 'words': ' '.join(words), 'source': src, **({'image': imgs['standard']} if 'standard' in imgs else {})})
    pos.append({'id': f'{name}-compact', 'format':'compact_seedqr', 'word_count':n, 'payload_hex': ent.hex(), 'expected_word_indices': idx, 'words': ' '.join(words), 'source': src, **({'image': imgs['compact']} if 'compact' in imgs else {})})
    report.append(f'{name}: {n} words ok, compact {len(ent)} bytes, nul={0 in ent}, lf={10 in ent}, cr={13 in ent}, images={list(imgs)}')

# spec body example
ex_digits = '192402220235174306311124037817700641198012901210'
ex_idx = [int(ex_digits[i:i+4]) for i in range(0,48,4)]
ex_ok,_ = checksum_ok(ex_idx)
report.append(f'spec example: checksum_ok={ex_ok}, words={" ".join(WL[i] for i in ex_idx)}')
img = REF/'docs/seed_qr/img/standard_12word.png'
if ex_ok:
    pos.append({'id':'spec-example-standard','format':'standard_seedqr','word_count':12,'payload_text':ex_digits,'payload_hex':ex_digits.encode().hex(),'expected_word_indices':ex_idx,'words':' '.join(WL[i] for i in ex_idx),'source':'docs/seed_qr/README.md "Generate the SeedQR"','image':{'path':str(img.relative_to(REF)),'sha256':hashlib.sha256(img.read_bytes()).hexdigest()}})

# mnemonic text forms
v4 = blocks[3][1].split(); v1 = blocks[0][1].split()
for nm, ws in (('vector4',v4),('vector1',v1)):
    idx = [IDX[w] for w in ws]
    pos.append({'id':f'{nm}-mnemonic-text','format':'mnemonic_text','word_count':len(ws),'payload_text':' '.join(ws),'payload_hex':' '.join(ws).encode().hex(),'expected_word_indices':idx,'source':'SeedSigner decode_qr.py SEED__MNEMONIC; words from '+nm})
    p4 = ' '.join(w[:4] for w in ws)
    pos.append({'id':f'{nm}-mnemonic-4letter','format':'mnemonic_4letter','word_count':len(ws),'payload_text':p4,'payload_hex':p4.encode().hex(),'expected_word_indices':idx,'source':'SeedSigner decode_qr.py SEED__FOUR_LETTER_MNEMONIC; words from '+nm})
t = ' '.join(v4)+'\n'
pos.append({'id':'vector4-mnemonic-text-trailing-newline','format':'mnemonic_text','word_count':12,'payload_hex':t.encode().hex(),'expected_word_indices':[IDX[w] for w in v4],'source':'SeedSigner strips surrounding whitespace (segment.strip())'})

# Public BIP39 cases whose text length overlaps the SeedSigner numeric-code compatibility window.
for size, words in ((51, ['act'] * 11 + ['abandon']), (96, ['abandon'] * 11 + ['bachelor'])):
    payload = ' '.join(words).encode()
    indices = [IDX[word] for word in words]
    assert len(payload) == size and checksum_ok(indices)[0]
    pos.append({'id':f'mnemonic-text-{size}-bytes','format':'mnemonic_text','word_count':12,'payload_hex':payload.hex(),'expected_word_indices':indices,'source':'Synthetic BIP39 mnemonic, independently checked against the fixed English word list and SHA-256 checksum'})

# standard SeedQR with 1-3 trailing bytes: SeedSigner uses len(segment) // 4 words and never parses the rest
d4, d1 = blocks[3][2], blocks[0][2]
idx4 = [IDX[w] for w in v4]; idx1 = [IDX[w] for w in v1]
for id_, payload, idx, what in (
        ('vector4-standard-trailing-2-digits', d4+'00', idx4, '2 trailing digits'),
        ('vector4-standard-trailing-newline', d4+'\n', idx4, 'trailing LF'),
        ('vector4-standard-trailing-letters', d4+'ab', idx4, '2 trailing non-digits'),
        ('vector1-standard-trailing-3-digits', d1+'123', idx1, '3 trailing digits')):
    pos.append({'id':id_,'format':'standard_seedqr','word_count':len(idx),'payload_text':payload,'payload_hex':payload.encode().hex(),'expected_word_indices':idx,'source':f'SeedSigner decode_qr.py SeedQrDecoder.add: num_words = len(segment) / 4, {what} ignored'})

# issue 656: compact bytes that are valid UTF-8
tsrc = (REF/'tests/test_seedqr.py').read_text()
lits = re.findall(r"^\s*(b['\"].*['\"]),\s*(?:#.*)?$", tsrc.split('entropy_bytes_tests = [')[1].split(']')[0], re.M)
ents = [ast.literal_eval(l) for l in lits]
picked = [e for e in ents if e != b'\x00'*16]
chosen = [next(e for e in picked if len(e)==16), next(e for e in picked if len(e)==32)]
for e in chosen:
    e.decode()
    idx = from_entropy(e)
    pos.append({'id':f'compact-utf8-valid-{len(e)}', 'format':'compact_seedqr','word_count':len(idx),'payload_hex':e.hex(),'expected_word_indices':idx,'words':' '.join(WL[i] for i in idx),'source':'tests/test_seedqr.py test_compact_seedqr_bytes_interpretable_as_str (issue #656)'})

# negatives
neg = []
def add(id_, hexv, reason, note=None, text_=None):
    d = {'id':id_, 'payload_hex':hexv, 'expected':'reject', 'reason':reason}
    if text_ is not None: d['payload_text'] = text_
    if note: d['baseline_note'] = note
    neg.append(d)
bad = d4[:-4] + f'{(int(d4[-4:])+1)%2048:04d}'
assert not checksum_ok([int(bad[i:i+4]) for i in range(0,48,4)])[0]
add('standard-bad-checksum', bad.encode().hex(), 'invalid BIP39 checksum', 'SeedSigner decoder does not check; Seed() relies on embit 0.8.0 mnemonic_to_seed (not verified locally)', bad)
oor = d4[:4] + '2048' + d4[8:]
add('standard-index-2048', oor.encode().hex(), 'word index out of range (>2047)', None, oor)
add('standard-47-digits', d4[:-1].encode().hex(), 'digit count not 48 or 96', None, d4[:-1])
add('standard-52-digits', (d4+'0000').encode().hex(), 'length // 4 is 13 words (only 12 or 24)', None, d4+'0000')
d60 = d4 + d4[:12]
add('standard-60-digits', d60.encode().hex(), '15 words not supported (only 12 or 24)', None, d60)
x = d4[:20]+'a'+d4[21:]
add('standard-non-digit', x.encode().hex(), 'non-digit character in standard SeedQR', None, x)
pre = 'seed:'+d4
add('standard-with-prefix', pre.encode().hex(), 'extra characters around digit stream', 'SeedSigner regex search matches, then int() fails; also rejected', pre)
for L in (15,17,24,31,33):
    e = bytes(range(0x80, 0x80+L))
    add(f'compact-{L}-bytes', e.hex(), 'byte payload length not 16 or 32' + (' (18-word entropy not supported)' if L==24 else ''))
bw = v4[:-1] + [WL[(IDX[v4[-1]]+1)%2048]]
assert not checksum_ok([IDX[w] for w in bw])[0]
add('mnemonic-bad-checksum', ' '.join(bw).encode().hex(), 'invalid BIP39 checksum', None, ' '.join(bw))
assert 'bitcoin' not in IDX
uw = v4[:-1]+['bitcoin']
add('mnemonic-unknown-word', ' '.join(uw).encode().hex(), 'word not in BIP39 English list', None, ' '.join(uw))
add('mnemonic-11-words', ' '.join(v4[:11]).encode().hex(), 'word count not 12 or 24', None, ' '.join(v4[:11]))
e15 = ast.literal_eval(blocks[0][4])[:20]
w15 = [WL[i] for i in from_entropy(e15)]
assert checksum_ok([IDX[w] for w in w15])[0] and len(w15)==15
add('mnemonic-15-words-valid-checksum', ' '.join(w15).encode().hex(), 'only 12 or 24 words supported', None, ' '.join(w15))
up = ' '.join(v4).upper()
add('mnemonic-uppercase', up.encode().hex(), 'words must be lowercase', None, up)
mixed = ' '.join([v4[0][:4]] + v4[1:])
add('mnemonic-mixed-forms', mixed.encode().hex(), 'mixing 4-letter prefixes and full words', None, mixed)
ds = '  '.join(v4)
add('mnemonic-double-space', ds.encode().hex(), 'words must be separated by single spaces', None, ds)
addr = 'tb1q8gk5z3dy7zv9ywe7synlrk58elz4hrne29cpdj'
add('not-seed-address', addr.encode().hex(), 'not a seed QR (bitcoin address)', None, addr)
ur = 'UR:CRYPTO-PSBT/1-3/LPADAXCFAXHLCYYNKOYLCWHDCXKKA'
add('not-seed-ur-psbt', ur.encode().hex(), 'not a seed QR (synthetic UR PSBT frame header)', None, ur)
add('empty', '', 'empty payload')

# Reserved or placeholder data from recognizable QR formats, at CompactSeedQR lengths.
for kind, text in (
        ('http-url', 'http://test.test'),
        ('https-url', 'https://example.com/seedqr-check'),
        ('bitcoin-uri', 'BITCOIN:?label=1'),
        ('bitcoin-address', '111GsChQR2U32pvwJcDNPoYHhGaekCCE'),
        ('ur-frame', 'UR:CRYPTO-PSBT/x')):
    payload = text.encode()
    assert len(payload) in (16, 32)
    add(f'not-seed-short-{kind}', payload.hex(), 'recognizable non-seed QR content', None, text)

ht = b'hello world 1234'
pos.append({'id':'compact-ascii-text-16','format':'compact_seedqr','word_count':12,'payload_text':ht.decode(),'payload_hex':ht.hex(),'expected_word_indices':from_entropy(ht),'words':' '.join(WL[i] for i in from_entropy(ht)),'source':'CompactSeedQR is defined only by a 16/32-byte payload; valid UTF-8 compact payloads exist (issue #656), so text-looking payloads cannot be excluded. Matches SeedSigner; the fingerprint confirmation step is the guard. Owner decision.'})

out = {
 'status':'confirmed by owner',
 'source_commit':SEEDSIGNER_COMMIT,
 'source':'SeedSigner docs/seed_qr/README.md (Test Vectors 1-9 and spec example), src/seedsigner/models/decode_qr.py, tests/test_seedqr.py',
 'license':'MIT; see ../qr/SeedSigner-LICENSE.txt',
 'scope':'Public specification and synthetic regression vectors; never fund these seeds',
 'wordlist':{'source':'BIP39 english.txt (checked via bip39 2.2.2 src/language/english.rs)','sha256_newline_joined':wl_sha},
 'detection_order':[
   'mnemonic_text: payload (surrounding whitespace trimmed) is 12 or 24 lowercase BIP39 words separated by single spaces; checksum must be valid',
   'mnemonic_4letter: same, but every word is the unique 4-letter prefix (or the full word if shorter); checksum must be valid',
   'recognizable non-seed QR content: reject before considering the CompactSeedQR length',
   'standard_seedqr: payload byte length // 4 is 12 or 24 (48-51 or 96-99 bytes); the first 48 or 96 bytes are ASCII digits read as 4-digit indices 0..2047; the remaining 0-3 bytes are ignored for SeedSigner compatibility; BIP39 checksum must be valid',
   'compact_seedqr: payload is exactly 16 or 32 bytes and matched none of the above; checksum is derived, not checked',
   'anything else: reject; decoded payload never leaves Rust'],
 'positive':pos, 'negative':neg}
OUT.write_text(json.dumps(out, indent=2, ensure_ascii=False)+'\n')
print('wordlist sha256', wl_sha)
print('\n'.join(report))
print('positive', len(pos), 'negative', len(neg))
