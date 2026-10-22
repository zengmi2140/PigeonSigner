// Runs only the unchanged bitcoinjs module of the pinned external Ian Coleman bundle.
const fs = require('fs'), vm = require('vm'), crypto = require('crypto');
const html = fs.readFileSync(process.argv[2], 'utf8');
if (crypto.createHash('sha256').update(html).digest('hex') !== process.argv[3]) throw Error('external bundle hash mismatch');
let block = [...html.matchAll(/<script[^>]*>([\s\S]*?)<\/script>/g)].map(m=>m[1]).find(s=>s.startsWith('!function(f)') && s.includes('.libs=f()'));
if (!block || !block.includes('},{},[1])(1)});')) throw Error('pinned entrypoint missing');
// Avoid loading its DOM entrypoint. No network APIs exist in this sandbox.
block = block.replace('},{},[1])(1)});', '},{},[])(99)});');
const context = {module:{exports:{}}, console:{warn(){},log(){}}, setTimeout, clearTimeout};
try { vm.runInNewContext(block, context, {timeout:10000}); } catch(e) { throw Error(e.message); }
const bitcoin = context.libs || context.module.exports;
const cases = JSON.parse(fs.readFileSync(0,'utf8'));
const output = cases.map(c => {
 const root = bitcoin.HDNode.fromSeedHex(c.seed);
 if(c.root && root.toBase58() !== c.root) throw Error('official BIP39 root mismatch');
 const pub = root.derivePath("m/84'/0'/0'/0/0");
 const address = bitcoin.address.fromOutputScript(bitcoin.script.witnessPubKeyHash.output.encode(pub.getIdentifier()),bitcoin.networks.bitcoin);
 return {fingerprint:root.getFingerprint().toString('hex'),address};
});
process.stdout.write(JSON.stringify(output));
