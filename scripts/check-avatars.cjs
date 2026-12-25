// Headless adapter checks. Pass an optional .pmx file as argv[2].
const fs = require('node:fs');
const assert = require('node:assert/strict');
require('../app/src/main/assets/character/engine.bundle.js');
const Z = globalThis.ZiYanEngine;
async function check(Adapter,bundle) {
  const adapter = new Adapter();
  await adapter.init({width:360,height:640,dpr:1});
  await adapter.load(bundle);
  assert.ok(adapter.loaded);
  adapter.resize(640,360,1);
  for(let i=0;i<20;i++) adapter.update(16,{mouthOpen:(i%5)/5});
  adapter.dispose();
  console.log(Adapter.name,'OK');
}
(async()=>{
  const triangle = new Float32Array([0,0,0,1,0,0,0,1,0]);
  const bytes = Buffer.from(triangle.buffer);
  const source = {asset:{version:'2.0'},scene:0,scenes:[{nodes:[0]}],nodes:[{mesh:0}],
    meshes:[{primitives:[{attributes:{POSITION:0}}]}],
    buffers:[{byteLength:36,uri:'tri.bin'}],
    bufferViews:[{buffer:0,byteLength:36}],
    accessors:[{bufferView:0,componentType:5126,count:3,type:'VEC3',min:[0,0,0],max:[1,1,0]}]};
  await check(Z.GltfAdapter,{source,buffers:{0:bytes,'tri.bin':bytes}});
  await check(Z.SpineAdapter,{skeleton:{skeleton:{spine:'4.1'},bones:[{name:'root'}],
    slots:[{name:'a',bone:'root',attachment:'a'}],
    skins:[{name:'default',attachments:{a:{a:{type:'region',width:24,height:48}}}}],animations:{idle:{}}}});
  if(process.argv[2]) await check(Z.PmxAdapter,{source:new Uint8Array(fs.readFileSync(process.argv[2]))});
})().catch(e=>{console.error(e.message);process.exitCode=1});
