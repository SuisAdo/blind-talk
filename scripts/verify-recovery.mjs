// Real MySQL/Redis/MQ, controlled providers; no production fault-injection endpoint.
import assert from 'node:assert/strict'
import {createServer} from 'node:http'
import {spawn,execFileSync} from 'node:child_process'
import {readFile,writeFile,mkdir} from 'node:fs/promises'
import {openSync,closeSync} from 'node:fs'
import {resolve} from 'node:path'
import {once} from 'node:events'
const root=resolve(import.meta.dirname,'..'),out=resolve(root,process.env.RECOVERY_OUTPUT||'.data/recovery');await mkdir(out,{recursive:true})
const settings=Object.fromEntries((await readFile(resolve(root,'.env'),'utf8')).split(/\r?\n/).filter(l=>/^[A-Z][A-Z0-9_]*=/.test(l)).map(l=>[l.slice(0,l.indexOf('=')),l.slice(l.indexOf('=')+1)]))
const env={...process.env,...settings,PORT:'8189',DB_URL:'jdbc:mysql://127.0.0.1:3318/blindtalk_recovery?serverTimezone=UTC',AI_MODE:'remote',STORAGE:'local',REDIS_ENABLED:'true',MQ_ENABLED:'true',LLM_URL:'http://127.0.0.1:8893/chat',LLM_KEY:'fixture',LLM_MODEL:'fixture',ASR_URL:'http://127.0.0.1:8893/asr',ASR_KEY:'fixture',ASR_MODEL:'fixture',LLM_USER_RPM:'300',LLM_GLOBAL_RPM:'3000',ASR_USER_RPM:'300',ASR_GLOBAL_RPM:'3000'}
if(!env.JAVA_HOME) {const {readdir}=await import('node:fs/promises');env.JAVA_HOME=resolve(root,'.data/p0',(await readdir(resolve(root,'.data/p0'))).find(n=>n.startsWith('zulu')))}
function sql(query){return execFileSync('docker',['exec','blindtalk-p2-mysql-1','sh','-c','exec mysql -uroot -p"$MYSQL_ROOT_PASSWORD" -N -B -e "$1"','_',query],{encoding:'utf8',stdio:['ignore','pipe','pipe']}).trim()}
sql("CREATE DATABASE IF NOT EXISTS blindtalk_recovery; GRANT ALL ON blindtalk_recovery.* TO 'blindtalk'@'%';")
let backend,token,gate=false,asrCalls=0,llmCalls=0;const pending=[],seen=new Map();const report={checks:[],startedAt:new Date().toISOString()}
const fixture=createServer(async(req,res)=>{
 const chunks=[];for await(const c of req)chunks.push(c)
 let result;
 if(req.url==='/asr'){asrCalls++;result={text:'两个线程先读到五，再分别加一写回六，读改写交错导致丢更新。'}}
 else {llmCalls++;const text=JSON.parse(Buffer.concat(chunks)).messages.at(-1).content;const c=JSON.parse(text.split('\n上次结构')[0]);if(gate)await new Promise(r=>pending.push(r));const count=(seen.get(c.answer)||0)+1;seen.set(c.answer,count);result={choices:[{message:{content:JSON.stringify({findings:[{checkpoint:c.question.checkpoints[0],verdict:'MISSING',quote:c.answer.includes('UI_FAIL')&&count<=2?'未出现的原话':c.answer}],followupId:'solution',feedback:'请说明解决方法'})}}]}}
 if(!res.destroyed){res.writeHead(200,{'Content-Type':'application/json'});res.end(JSON.stringify(result))}
})
fixture.listen(8893,'127.0.0.1');await once(fixture,'listening')
const base='http://127.0.0.1:8189/api';let epoch=0
async function api(path,body,status=200,auth=token){const r=await fetch(base+path,{method:body?'POST':'GET',headers:{...(auth?{Authorization:'Bearer '+auth}:{}),...(body instanceof FormData?{}:{'Content-Type':'application/json'})},body:body instanceof FormData?body:body?JSON.stringify(body):undefined,signal:AbortSignal.timeout(10000)});assert.equal(r.status,status,path);return r.headers.get('content-type')?.includes('application/json')?r.json():Buffer.from(await r.arrayBuffer())}
async function until(fn,seconds=90){const deadline=Date.now()+seconds*1000;while(Date.now()<deadline){const value=await fn();if(value)return value;await new Promise(r=>setTimeout(r,200))}throw Error('validation deadline exceeded')}
async function stop(){if(backend&&backend.exitCode===null){backend.kill();await once(backend,'exit')}backend=null}
async function start(storage){env.STORAGE=storage;const fd=openSync(resolve(out,`backend-${++epoch}.log`),'w');backend=spawn(resolve(env.JAVA_HOME,'bin/java.exe'),['-jar','server/target/blind-talk-0.1.0.jar','--spring.profiles.active=full','--blind.lease-ms=6000','--blind.recovery-delay-ms=1000'],{cwd:root,env,stdio:['ignore',fd,fd],windowsHide:true});closeSync(fd);await until(async()=>{if(backend.exitCode!==null)throw Error('backend exited; inspect backend-'+epoch+'.log');try{return (await fetch('http://127.0.0.1:8189/actuator/health')).ok}catch{return false}})}
const create=()=>api('/sessions',{questionId:'volatile-v1'})
async function submit(s,body){const input={requestId:crypto.randomUUID(),version:s.version,...body},path=`/sessions/${s.id}/turns/${s.current_turn}/answers`;const j=await api(path,input,202);assert.equal((await api(path,input,202)).id,j.id);return j}
function ownId(id){assert.match(id,/^[a-f0-9-]{36}$/);return id}
async function completed(j){return until(async()=>{const value=await api('/jobs/'+j.id);assert.notEqual(value.state,'FAILED',value.last_error);return value.state==='COMPLETED'&&value})}
try {
 if(process.argv.includes('--serve')) {
   await start(process.argv.includes('--skip-minio')?'local':'minio');
   console.log('Browser validation backend ready at 8189; controlled providers only');
   await new Promise(resolve=>{process.once('SIGINT',resolve);process.once('SIGTERM',resolve)});
 } else {
 await start('local');const account=await api('/auth/register',{username:'recovery_'+Date.now(),password:'recovery-validation'});token=account.token
 const bytes=await readFile(resolve(root,'.data/p2/spoken-fixture.webm'));const upload=async()=>{const f=new FormData();f.append('file',new Blob([bytes],{type:'audio/webm'}),'answer.webm');f.append('requestId',crypto.randomUUID());return api('/audio',f)}
 const local=await upload();gate=true;const s=await create(),job=await submit(s,{audioId:local.id})
 await until(async()=>{const j=await api('/jobs/'+job.id);const snap=await api('/sessions/'+s.id);return j.stage==='DIAGNOSE'&&j.state==='RUNNING'&&pending.length>0&&snap.turns[0].transcript})
 await stop();gate=false;pending.splice(0).forEach(r=>r());await start('local');const recovered=await completed(job)
 assert.equal(asrCalls,1);assert.equal((await api('/sessions/'+s.id)).turns.length,2);report.checks.push({name:'process_restart_after_transcript',asrCalls,llmCalls,attempts:recovered.attempts,nextTurns:1})
 // Hold a request, expire its database execution right, then let the late response arrive.
 gate=true;const lateSession=await create(),lateJob=await submit(lateSession,{text:'旧执行者迟到验证'});await until(()=>pending.length>0)
 sql(`UPDATE blindtalk_recovery.job SET lease_until=0 WHERE id='${ownId(lateJob.id)}';`)
 gate=false;pending.splice(0).forEach(r=>r());await completed(lateJob)
 assert.equal((await api('/sessions/'+lateSession.id)).turns.length,2);report.checks.push({name:'expired_executor_late_response',nextTurns:1})
 if(!process.argv.includes('--skip-minio')) {
 await stop();await start('minio');assert.deepEqual(await api('/audio/'+local.id),bytes)
 const objectAudio=await upload();assert.deepEqual(await api('/audio/'+objectAudio.id),bytes)
 const objectKey=sql(`SELECT object_key FROM blindtalk_recovery.audio_file WHERE id='${ownId(objectAudio.id)}';`)
 const anonymous=await fetch((env.MINIO_URL||'http://127.0.0.1:9018')+'/blindtalk-audio/'+objectKey);assert.equal(anonymous.status,403)
 await api('/audio/'+objectAudio.id,undefined,401,null)
 const other=await api('/auth/register',{username:'other_'+Date.now(),password:'other-validation'});await api('/audio/'+objectAudio.id,undefined,404,other.token)
 const audioSession=await create();await completed(await submit(audioSession,{audioId:objectAudio.id}));await stop();await start('local');assert.deepEqual(await api('/audio/'+objectAudio.id),bytes)
 report.checks.push({name:'private_minio_and_storage_switch',anonymousStatus:anonymous.status,oldLocalReadable:true,minioReadableAfterSwitchBack:true})
 } else report.skipped=['private_minio_and_storage_switch'];
 report.passed=true
 }
}catch(e){report.passed=false;report.error=e.message;process.exitCode=1}
finally{gate=false;pending.splice(0).forEach(r=>r());await stop();fixture.closeAllConnections();fixture.close();await writeFile(resolve(out,process.argv.includes('--serve')?'serve-result.json':'result.json'),JSON.stringify(report,null,2));console.log(JSON.stringify(report))}
