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
const request=JSON.parse(fs.readFileSync(0,'utf8'));
if(request.accounts) {
 const output=request.accounts.map(({seed,path,mainnet,include_private})=>{
  const root=bitcoin.HDNode.fromSeedHex(seed,mainnet?bitcoin.networks.bitcoin:bitcoin.networks.testnet);
  const account=root.derivePath(path.replace(/h/g,"'"));
  const fingerprint=root.getFingerprint().toString('hex');
  const result={fingerprint,xpub:account.neutered().toBase58()};
  if(include_private)result.xprv=account.toBase58();
  return result;
 });
 process.stdout.write(JSON.stringify(output));
 return;
}
const seed=request.seed;
const cases=[];
for(const [network,coin] of [['bitcoin',0],['signet',1]])for(const account of [0,1]) for(const purpose of [44,49,84,86]) {
 const parameters=coin===0?bitcoin.networks.bitcoin:bitcoin.networks.testnet;
 const root=bitcoin.HDNode.fromSeedHex(seed,parameters);
 const path=`m/${purpose}'/${coin}'/${account}'`;
 const node=root.derivePath(path).neutered();
 const fingerprint=root.getFingerprint().toString('hex');
 const xpub=node.toBase58();
 cases.push({purpose,network,coin_type:coin,account,fingerprint,xpub,text_qr:`[${fingerprint}/${purpose}h/${coin}h/${account}h]${xpub}`,public_key:node.keyPair.getPublicKeyBuffer().toString("hex"),chain_code:node.chainCode.toString("hex")});
}
process.stdout.write(JSON.stringify(cases));
