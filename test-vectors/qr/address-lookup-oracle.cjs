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
const out=[];
for(const q of request.queries) {
 const parameters=q.coin===0?bitcoin.networks.bitcoin:bitcoin.networks.testnet;
 const node=bitcoin.HDNode.fromSeedHex(request.seed,parameters).derivePath(`m/84'/${q.coin}'/${q.account}'`).neutered();
 const child=node.derive(q.chain).derive(q.index);
 out.push(Object.assign({},q,{address:bitcoin.address.fromOutputScript(bitcoin.script.witnessPubKeyHash.output.encode(child.getIdentifier()),parameters)}));
}
process.stdout.write(JSON.stringify(out));
