// Run the BIP39 (Pavol Rusnak jsbip39 + sjcl + English wordlist) and bitcoinjs modules
// from the hash-pinned offline Coleman bundle. stdin: JSON array of 32-byte entropy hex
// strings; stdout: JSON array with words, seed and the Signet m/84'/1'/0' account.
const fs = require('fs'), vm = require('vm'), crypto = require('crypto');
const html = fs.readFileSync(process.argv[2], 'utf8');
if (crypto.createHash('sha256').update(html).digest('hex') !== process.argv[3]) throw Error('Coleman bundle digest mismatch');
const blocks = [...html.matchAll(/<script[^>]*>([\s\S]*?)<\/script>/g)].map(m => m[1]);
const pick = (test, name) => {
  const found = blocks.filter(test);
  if (found.length !== 1) throw Error(name + ' block not unique');
  return found[0];
};
let bitcoinjs = pick(s => s.startsWith('!function(f)') && s.includes('.libs=f()'), 'bitcoinjs');
if (!bitcoinjs.includes('},{},[1])(1)});')) throw Error('Coleman entrypoint missing');
bitcoinjs = bitcoinjs.replace('},{},[1])(1)});', '},{},[])(99)});');
const sjcl = pick(s => s.startsWith('// Select components from sjcl'), 'sjcl');
const english = pick(s => s.includes('WORDLISTS["english"] = ['), 'english wordlist');
const mnemonicJs = pick(s => s.includes('Pavol Rusnak') && s.includes('toMnemonic'), 'jsbip39');
// jsbip39 reads its PBKDF2 round count from the page UI; the bundle selects 2048 (BIP39) by default.
if (!html.includes('<option value="2048" selected>')) throw Error('Coleman PBKDF2 default changed');
const $ = () => ({find: () => ({val: () => '2048'})});
const context = {module: {exports: {}}, console: {warn() {}, log() {}}, setTimeout, clearTimeout, $};
vm.createContext(context);
for (const code of [bitcoinjs, sjcl, english, mnemonicJs]) vm.runInContext(code, context, {timeout: 10000});
vm.runInContext('globalThis.__m = new Mnemonic("english");', context);
const bitcoin = context.libs || context.module.exports;
const entropies = JSON.parse(fs.readFileSync(0, 'utf8'));
const out = entropies.map(hex => {
  const bytes = [...Buffer.from(hex, 'hex')];
  if (bytes.length !== 32) throw Error('entropy must be 32 bytes');
  context.__bytes = bytes;
  const phrase = vm.runInContext('__m.toMnemonic(__bytes)', context);
  context.__phrase = phrase;
  const seed = vm.runInContext('__m.toSeed(__phrase, "")', context);
  const root = bitcoin.HDNode.fromSeedHex(seed, bitcoin.networks.testnet);
  const account = root.derivePath("m/84'/1'/0'");
  const child = account.derive(0).derive(0);
  return {
    words: phrase.split(' '),
    seed_hex: seed,
    master_fingerprint: root.getFingerprint().toString('hex'),
    account_tpub: account.neutered().toBase58(),
    child_0_0_public_key: child.keyPair.getPublicKeyBuffer().toString('hex'),
    child_0_0_address: bitcoin.address.fromOutputScript(bitcoin.script.witnessPubKeyHash.output.encode(child.getIdentifier()), bitcoin.networks.testnet)
  };
});
process.stdout.write(JSON.stringify(out));
