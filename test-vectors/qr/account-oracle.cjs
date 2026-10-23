// Execute the pinned external bitcoinjs module without its browser entrypoint or network APIs.
const fs=require('fs'),vm=require('vm'),crypto=require('crypto');
const html=fs.readFileSync(process.argv[2],'utf8');
if(crypto.createHash('sha256').update(html).digest('hex')!==process.argv[3])throw Error('external bundle hash mismatch');
let block=[...html.matchAll(/<script[^>]*>([\s\S]*?)<\/script>/g)].map(m=>m[1]).find(s=>s.startsWith('!function(f)')&&s.includes('.libs=f()'));
if(!block||!block.includes('},{},[1])(1)});'))throw Error('pinned entrypoint missing');
block=block.replace('},{},[1])(1)});','},{},[])(99)});');
const context={module:{exports:{}},console:{warn(){},log(){}},setTimeout,clearTimeout};
vm.runInNewContext(block,context,{timeout:10000});
const bitcoin=context.libs||context.module.exports;
const seed=JSON.parse(fs.readFileSync(0,'utf8')).seed;
const cases=[];
for(const [network,coin] of [['bitcoin',0],['signet',1]])for(const account of [0,1]) {
 const parameters=coin===0?bitcoin.networks.bitcoin:bitcoin.networks.testnet;
 const root=bitcoin.HDNode.fromSeedHex(seed,parameters);
 const path=`m/84'/${coin}'/${account}'`;
 const node=root.derivePath(path).neutered();
 const fingerprint=root.getFingerprint().toString('hex');
 const xpub=node.toBase58();
 const addresses=chain=>[0,1,2].map(i=>{
  const child=node.derive(chain).derive(i);
  return bitcoin.address.fromOutputScript(bitcoin.script.witnessPubKeyHash.output.encode(child.getIdentifier()),parameters);
 });
 cases.push({network,coin_type:coin,account,fingerprint,xpub,text_qr:`[${fingerprint}/84h/${coin}h/${account}h]${xpub}`,receive:addresses(0),change:addresses(1)});
}
process.stdout.write(JSON.stringify(cases));
