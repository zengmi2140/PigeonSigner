// Execute only the bitcoinjs module from the hash-pinned offline Coleman bundle.
const fs = require('fs'), vm = require('vm'), crypto = require('crypto');
const html = fs.readFileSync(process.argv[2], 'utf8');
if (crypto.createHash('sha256').update(html).digest('hex') !== process.argv[3]) throw Error('Coleman bundle digest mismatch');
let block = [...html.matchAll(/<script[^>]*>([\s\S]*?)<\/script>/g)].map(m => m[1]).find(s => s.startsWith('!function(f)') && s.includes('.libs=f()'));
if (!block || !block.includes('},{},[1])(1)});')) throw Error('Coleman entrypoint missing');
block = block.replace('},{},[1])(1)});', '},{},[])(99)});');
const context = {module:{exports:{}}, console:{warn(){},log(){}}, setTimeout, clearTimeout};
vm.runInNewContext(block, context, {timeout:10000});
const bitcoin = context.libs || context.module.exports;
const seed = fs.readFileSync(0, 'utf8').trim();
const root = bitcoin.HDNode.fromSeedHex(seed, bitcoin.networks.testnet);
const account = root.derivePath("m/84'/1'/0'");
const child = account.derive(0).derive(0);
process.stdout.write(JSON.stringify({
  master_fingerprint: root.getFingerprint().toString('hex'),
  account_tpub: account.neutered().toBase58(),
  child_0_0_public_key: child.keyPair.getPublicKeyBuffer().toString('hex'),
  child_0_0_address: bitcoin.address.fromOutputScript(bitcoin.script.witnessPubKeyHash.output.encode(child.getIdentifier()), bitcoin.networks.testnet)
}));
