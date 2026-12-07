// Actual Pi RPC smoke without a provider call or echoing tokens/prompts/history.
// Usage: node scripts/smoke.mjs https://host /path/to/connection-token [/path/to/admin-token]
import { readFile } from 'node:fs/promises';
import http from 'node:http';
import https from 'node:https';
import { randomBytes, createHash } from 'node:crypto';
const [base, tokenPath, adminPath] = process.argv.slice(2);
if (!base || !tokenPath) throw Error('base URL and private connection-token file required');
const token = (await readFile(tokenPath, 'utf8')).trim();
const admin = adminPath ? (await readFile(adminPath, 'utf8')).trim() : null;
// Optional direct-origin diagnostic still validates the original hostname and CA.
const connect = process.env.SMOKE_CONNECT_IP ? {lookup: (_host,_options,callback)=>callback(null,[{address:process.env.SMOKE_CONNECT_IP,family:4}])} : {};
async function request(path, {method='GET',body,credential=token,expected=200}={}) {
  const url = new URL(path,base);
  const payload=body?JSON.stringify(body):undefined;
  return new Promise((resolve,reject)=>{
    const req=(url.protocol==='https:'?https:http).request(url,{...connect,method,timeout:45000,headers:{'Authorization':`Bearer ${credential}`,...(payload?{'Content-Type':'application/json','Content-Length':Buffer.byteLength(payload)}:{})}},response=>{
      if(response.statusCode!==expected){response.resume();return reject(Error(`${method} ${path}: HTTP ${response.statusCode}, expected ${expected}`));}
      let raw='';response.setEncoding('utf8');response.on('data',data=>{raw+=data;if(raw.length>2*1024*1024)req.destroy(Error('oversized HTTP response'));});
      response.on('end',()=>{try{resolve(JSON.parse(raw));}catch(e){reject(e);}});
    });
    req.on('timeout',()=>req.destroy(Error('HTTP timeout')));req.on('error',reject);req.end(payload);
  });
}
if ((await request('/health')).status !== 'ok') throw Error('health failed');
await request('/api/v1/info',{credential:'invalid',expected:401});
const info = await request('/api/v1/info');
if (info.protocolVersion !== 1 || info.piVersion !== '1.8.0') throw Error('unexpected info/protocol/Pi');
const projects = (await request('/api/v1/projects')).projects;
if (!projects?.length) throw Error('no configured projects');
const session = await request('/api/v1/sessions',{method:'POST',body:{projectId:projects[0].id}});
if (!session.sessionId) throw Error('session missing');
const target = new URL(`/api/v1/events?sessionId=${encodeURIComponent(session.sessionId)}&since=0`,base);
const key = randomBytes(16).toString('base64');
const result = await new Promise((resolve,reject)=>{
  const transport = target.protocol === 'https:' ? https : http;
  const timeout = setTimeout(()=>reject(Error('RPC timeout')),45000);
  let socket, buffer=Buffer.alloc(0), hello=false, state=false, models=false;
  const ids = {state:'smoke-state-'+Date.now(),models:'smoke-models-'+Date.now()};
  function finish(error) {clearTimeout(timeout);socket?.destroy();error?reject(error):resolve({hello,state,models});}
  function send(record) {
    const bytes=Buffer.from(JSON.stringify({type:'rpc',id:record.id,record}));
    if(bytes.length>=126) throw Error('smoke command unexpectedly long');
    const mask=randomBytes(4),frame=Buffer.alloc(6+bytes.length);
    frame[0]=0x81;frame[1]=0x80|bytes.length;mask.copy(frame,2);
    for(let i=0;i<bytes.length;i++)frame[6+i]=bytes[i]^mask[i%4];
    socket.write(frame);
  }
  function consume(chunk) {
    buffer=Buffer.concat([buffer,chunk]);
    if(buffer.length>2*1024*1024) return finish(Error('oversized WS buffer'));
    while(buffer.length>=2) {
      const opcode=buffer[0]&15;
      let length=buffer[1]&127,offset=2;
      if(length===126){if(buffer.length<4)return;length=buffer.readUInt16BE(2);offset=4;}
      if(length===127){if(buffer.length<10)return;const n=buffer.readBigUInt64BE(2);if(n>1048576n)return finish(Error('oversized WS frame'));length=Number(n);offset=10;}
      if(buffer.length<offset+length)return;
      const payload=buffer.subarray(offset,offset+length);buffer=buffer.subarray(offset+length);
      if(opcode===8)return finish(Error('unexpected WS close'));
      if(opcode!==1)continue;
      let event;try{event=JSON.parse(payload.toString());}catch{return finish(Error('invalid JSON event'));}
      if(event.type==='hello'){hello=true;send({type:'get_state',id:ids.state});send({type:'get_available_models',id:ids.models});}
      if(event.type==='rpc'&&event.record?.type==='response') {
        const record=event.record;
        if(record.id===ids.state){if(record.success!==true)return finish(Error('get_state failed'));state=true;}
        if(record.id===ids.models){if(record.success!==true)return finish(Error('get_available_models failed'));models=true;}
      }
      if(hello&&state&&models)return finish();
    }
  }
  const req=transport.request(target,{...connect,headers:{Authorization:`Bearer ${token}`,Connection:'Upgrade',Upgrade:'websocket','Sec-WebSocket-Version':'13','Sec-WebSocket-Key':key}});
  req.on('upgrade',(response,stream,head)=>{
    socket=stream;
    const expected=createHash('sha1').update(key+'258EAFA5-E914-47DA-95CA-C5AB0DC85B11').digest('base64');
    if(response.headers['sec-websocket-accept']!==expected)return finish(Error('invalid WS accept'));
    socket.on('data',consume);socket.on('error',finish);if(head.length)consume(head);
  });
  req.on('response',response=>finish(Error('WS upgrade HTTP '+response.statusCode)));
  req.on('error',finish);req.end();
});
await request(`/api/v1/sessions/${encodeURIComponent(session.sessionId)}/history?limit=10`);
if (admin) {
  await request('/api/v1/updates/status',{credential:token,expected:401});
  await request('/api/v1/updates/status',{credential:admin});
}
console.log(JSON.stringify({health:true,authentication:true,serverVersion:info.serverVersion,piVersion:info.piVersion,sessionOpened:true,websocket:result,history:true,adminSeparation:!!admin}));
