// Explicit opt-in: bounded real-provider comparison. All failures remain in the report.
import assert from 'node:assert/strict'
import {readFile,writeFile,mkdir,readdir,appendFile} from 'node:fs/promises'
import {openSync,closeSync} from 'node:fs'
import {spawn,execFileSync} from 'node:child_process'
import {resolve} from 'node:path'
import {once} from 'node:events'
import {createHash} from 'node:crypto'
if(!process.argv.includes('--live'))throw Error('Use --live to authorize this small real ASR/LLM comparison')
const root=resolve(import.meta.dirname,'..'),out=resolve(root,'.data/diagnosis');await mkdir(out,{recursive:true})
const runId=new Date().toISOString().replace(/[:.]/g,'-'),runDir=resolve(out,'runs',runId);await mkdir(runDir,{recursive:true})
const config=Object.fromEntries((await readFile(resolve(root,'.env'),'utf8')).split(/\r?\n/).filter(l=>/^[A-Z][A-Z0-9_]*=/.test(l)).map(l=>[l.slice(0,l.indexOf('=')),l.slice(l.indexOf('=')+1)]))
const env={...process.env,...config,PORT:'8189',AI_MODE:'remote',STORAGE:'local',REDIS_ENABLED:'false',MQ_ENABLED:'false'}
for(const name of ['LLM_URL','LLM_KEY','LLM_MODEL','ASR_URL','ASR_KEY','ASR_MODEL'])if(!env[name])throw Error('Missing local configuration '+name)
const jdk=env.JAVA_HOME||resolve(root,'.data/p0',(await readdir(resolve(root,'.data/p0'))).find(n=>n.startsWith('zulu')))
const baseline=resolve(root,process.env.BASELINE_JAR||'.data/diagnosis/baseline-v2.jar'),candidate=resolve(root,'server/target/blind-talk-0.1.0.jar')
const cases=JSON.parse(await readFile(resolve(root,'server/src/main/resources/diagnosis-regressions.json'),'utf8'))
const report={labelStatus:'engineering_regression_expectations_pending_human_review',models:{llm:env.LLM_MODEL,asr:env.ASR_MODEL},caseCount:cases.length,phases:{},artifactHashes:{},scope:'candidate recorded audio; baseline receives the identical raw transcript as text; no claim of ASR recognition accuracy'}
report.runId=runId;
async function saveReport(){const json=JSON.stringify(report,null,2);await writeFile(resolve(runDir,'comparison.json'),json);await writeFile(resolve(out,'comparison.json'),json)}
async function event(value){const json=JSON.stringify(value);await appendFile(resolve(runDir,'events.jsonl'),json+'\n');console.log(json)}
if(process.argv.includes('--reuse-baseline')) {
 const previous=JSON.parse(await readFile(resolve(out,'comparison-v3.json'),'utf8'));
 report.phases.baseline=previous.phases.baseline;
 report.baselineReusedFrom='comparison-v3.json';
}
for(const [name,path]of Object.entries({baseline,candidate}))report.artifactHashes[name]=createHash('sha256').update(await readFile(path)).digest('hex')
if(report.baselineReusedFrom) {
 const previous=JSON.parse(await readFile(resolve(out,report.baselineReusedFrom),'utf8'));
 assert.equal(previous.artifactHashes.baseline,report.artifactHashes.baseline,'Cached baseline artifact changed');
 for(const item of cases)assert.equal(report.phases.baseline.find(r=>r.id===item.id)?.expected,item.expected,'Cached baseline cases changed');
}
let backend,token
const base='http://127.0.0.1:8189/api'
function sql(query){return execFileSync('docker',['exec','blindtalk-p2-mysql-1','sh','-c','exec mysql -uroot -p"$MYSQL_ROOT_PASSWORD" -N -B -e "$1"','_',query],{encoding:'utf8',stdio:['ignore','pipe','pipe']}).trim()}
async function stop(){if(backend&&backend.exitCode===null){backend.kill();await once(backend,'exit')}backend=null}
async function api(path,body,status=200){const r=await fetch(base+path,{method:body?'POST':'GET',headers:{Authorization:'Bearer '+(token||''),...(body instanceof FormData?{}:{'Content-Type':'application/json'})},body:body instanceof FormData?body:body?JSON.stringify(body):undefined,signal:AbortSignal.timeout(15000)});assert.equal(r.status,status,path);return r.headers.get('content-type')?.includes('application/json')?r.json():Buffer.from(await r.arrayBuffer())}
async function start(phase,jar){const database='blindtalk_diagnosis_'+phase;sql(`CREATE DATABASE IF NOT EXISTS ${database}; GRANT ALL ON ${database}.* TO 'blindtalk'@'%';`);env.DB_URL=`jdbc:mysql://127.0.0.1:3318/${database}?serverTimezone=UTC`;const fd=openSync(resolve(runDir,phase+'-server.log'),'w');backend=spawn(resolve(jdk,'bin/java.exe'),['-jar',jar,'--spring.profiles.active=full'],{cwd:root,env,stdio:['ignore',fd,fd],windowsHide:true});closeSync(fd);const end=Date.now()+60000;while(Date.now()<end){if(backend.exitCode!==null)throw Error('Backend exited; inspect '+phase+'-server.log');try{if((await fetch('http://127.0.0.1:8189/actuator/health')).ok)break}catch{}await new Promise(r=>setTimeout(r,300))}token=(await api('/auth/register',{username:'diagnosis_'+phase+'_'+Date.now(),password:'diagnosis-validation'})).token}
async function answer(session,body){const path=`/sessions/${session.id}/turns/${session.current_turn}/answers`,input={requestId:crypto.randomUUID(),version:session.version,...body},begin=Date.now();const j=await api(path,input,202);assert.equal((await api(path,input,202)).id,j.id);const end=Date.now()+180000;while(Date.now()<end){const job=await api('/jobs/'+j.id);if(job.state==='FAILED')throw Error(job.last_error);if(job.state==='COMPLETED'){const snapshot=await api('/sessions/'+session.id),turn=snapshot.turns.find(t=>t.id===session.current_turn),diagnosis=JSON.parse(turn.diagnosis),calls=await api('/jobs/'+j.id+'/calls');assert.ok(diagnosis.findings.every(f=>turn.transcript.includes(f.quote)));return {sessionId:session.id,jobId:j.id,raw:turn.transcript,diagnosis,hints:turn.transcript_hints?JSON.parse(turn.transcript_hints):null,routing:turn.routing_decision?JSON.parse(turn.routing_decision):null,selected:snapshot.turns.find(t=>t.id===snapshot.current_turn).prompt_id,elapsedMs:Date.now()-begin,calls,snapshot}}await new Promise(r=>setTimeout(r,300))}throw Error('Job deadline exceeded')}
try{
 for(const phase of process.argv.includes('--reuse-baseline')?['candidate']:['candidate','baseline']){
  await start(phase,phase==='candidate'?candidate:baseline);const rows=report.phases[phase]=[]
  for(const item of cases){const row={id:item.id,expected:item.expected,reason:item.reason};try{
    const session=await api('/sessions',{questionId:'volatile-v1'});let body
    if(phase==='candidate'&&item.audioFixture){const f=new FormData();f.append('requestId',crypto.randomUUID());f.append('file',new Blob([await readFile(resolve(root,item.audioFixture))],{type:'audio/webm'}),'answer.webm');body={audioId:(await api('/audio',f)).id}}
    else body={text:item.text||report.phases.candidate.find(r=>r.id===item.id)?.raw}
    const result=await answer(session,body);const {snapshot,...saved}=result;Object.assign(row,saved);row.matched=row.selected===item.expected
    if(phase==='candidate'&&item.id==='interleaving-clean'){
      const followup=await answer(snapshot,{text:'volatile 只保证可见性，不保证复合读改写原子。读改写会丢更新，用 synchronized 保护整个过程或用 AtomicInteger.incrementAndGet。'});const {snapshot:ignored,...evidence}=followup;report.followupContinuation={...evidence,noMechanismRepeat:followup.selected!=='mechanism'}
    }
  }catch(e){row.error=e.message;row.matched=false}rows.push(row);await saveReport();await event({phase,id:item.id,matched:row.matched,selected:row.selected,error:row.error})}
  await stop()
 }
 report.summary=Object.fromEntries(Object.entries(report.phases).map(([phase,rows])=>[phase,{matched:rows.filter(r=>r.matched).length,total:rows.length,calls:rows.reduce((n,r)=>n+(r.calls?.length||0),0),quoteValidationPassed:rows.filter(r=>r.diagnosis).length}]))
 report.pairedRawEquality=cases.map(c=>({id:c.id,equal:report.phases.candidate.find(r=>r.id===c.id)?.raw===report.phases.baseline.find(r=>r.id===c.id)?.raw}));
 report.completed=true
}catch(e){report.error=e.message;process.exitCode=1}
finally{await stop();await saveReport();await event(report.summary||{error:report.error})}
