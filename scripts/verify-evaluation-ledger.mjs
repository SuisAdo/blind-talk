// Engineering-only process proof: synthetic text and review declarations, never real human labels.
import assert from 'node:assert/strict'
import {spawn} from 'node:child_process'
import {once} from 'node:events'
import {readFileSync,writeFileSync,mkdirSync,readdirSync,openSync,closeSync} from 'node:fs'
import {resolve,dirname,relative} from 'node:path'
import {fileURLToPath} from 'node:url'
const root=resolve(dirname(fileURLToPath(import.meta.url)),'..')
const out=resolve(root,process.env.EVALUATION_OUTPUT||'.data/evaluation-c1/process-'+Date.now())
assert.ok(out.startsWith(resolve(root,'.data')+'/')||out.startsWith(resolve(root,'.data')+'\\'),'verification output must stay under project .data')
const quality=resolve(out,'quality');mkdirSync(quality,{recursive:true})
const jdk=process.env.JAVA_HOME||resolve(root,'.data/p0',readdirSync(resolve(root,'.data/p0')).find(n=>n.startsWith('zulu21')))
const java=resolve(jdk,'bin/java.exe'),jar=resolve(root,'server/target/blind-talk-0.1.0.jar')
const db='jdbc:h2:file:'+resolve(out,'db').replaceAll('\\','/')+';MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_ON_EXIT=FALSE;WRITE_DELAY=0'
const port=18196,base=`http://127.0.0.1:${port}/api`
let backend,token='',owner='',commandSequence=0
const env={...process.env,JAVA_HOME:jdk}
const save=(path,value)=>{mkdirSync(dirname(path),{recursive:true});writeFileSync(path,typeof value==='string'?value:JSON.stringify(value,null,2))}
async function command(name,exe,args,allowFailure=false) {
  const child=spawn(exe,args,{cwd:root,env,windowsHide:true,stdio:['ignore','pipe','pipe']})
  let output='';child.stdout.on('data',d=>output+=d);child.stderr.on('data',d=>output+=d)
  const log=resolve(out,`${++commandSequence}-${name}.log`)
  const [code]=await once(child,'exit');save(log,output)
  if(!allowFailure&&code!==0)throw Error(name+' failed: '+relative(root,log))
  return {code,output}
}
async function cli(kind,commandName,extra=[],failure=false) {
  const result=await command(kind+'-'+commandName,'pwsh',['-NoProfile','-File',`scripts/${kind}.ps1`,'-Command',commandName,'-Owner',owner,
    '-Directory',relative(root,quality),'-DatabaseUrl',db,...extra],failure)
  const match=result.output.match(new RegExp((kind==='quality'?'Quality':'Evaluation')+' result: (.+)'))
  return {...result,value:match?JSON.parse(match[1]):null}
}
async function api(path,body) {
  const response=await fetch(base+path,{method:body?'POST':'GET',headers:{'Content-Type':'application/json',Authorization:'Bearer '+token},
    body:body?JSON.stringify(body):undefined,signal:AbortSignal.timeout(10000)})
  const value=await response.json();assert.ok(response.ok,path+' '+response.status);return value
}
async function until(fn){const deadline=Date.now()+45000;while(Date.now()<deadline){if(await fn())return;await new Promise(r=>setTimeout(r,200))}throw Error('process proof timeout')}
async function stop(){
  if(backend&&backend.exitCode===null){
    const child=backend,exited=once(child,'exit')
    const timer=setTimeout(()=>{if(child.exitCode===null)child.kill()},5000)
    try{await fetch(`http://127.0.0.1:${port}/actuator/shutdown`,{method:'POST',signal:AbortSignal.timeout(2000)})}catch{}
    await exited;clearTimeout(timer)
  }
  backend=null
}
async function sql(name,text) {
  const h2root=resolve(root,'.maven/repository/com/h2database/h2');const version=readdirSync(h2root).find(n=>/^\d/.test(n))
  const r=await command(name,java,['-cp',resolve(h2root,version,`h2-${version}.jar`),'org.h2.tools.Shell','-url',db,'-user','sa','-password','','-sql',text])
  assert.doesNotMatch(r.output,/Error:/);return r.output
}
try {
  // Verify the port is unoccupied before launching our own process.
  try {await fetch(`http://127.0.0.1:${port}/actuator/health`,{signal:AbortSignal.timeout(500)});throw Error('process proof port occupied')}
  catch(e){if(e.message==='process proof port occupied')throw e}
  const fd=openSync(resolve(out,'backend.log'),'w')
  backend=spawn(java,['-jar',jar,'--spring.profiles.active=demo',`--server.port=${port}`,`--spring.datasource.url=${db}`,
    '--server.address=127.0.0.1','--management.endpoint.shutdown.enabled=true','--management.endpoints.web.exposure.include=shutdown',
    '--blind.maintenance-mode=true','--blind.worker-enabled=true','--blind.recovery-delay-ms=100'],{cwd:root,env,windowsHide:true,stdio:['ignore',fd,fd]});closeSync(fd)
  await until(async()=>{if(backend.exitCode!==null)throw Error('fixture backend exited');try{return (await fetch(base+'/config')).ok}catch{return false}})
  const auth=await api('/auth/register',{username:'eval_'+Date.now(),password:'engineering-fixture-only'});token=auth.token;owner=auth.userId
  const s=await api('/sessions',{questionId:'volatile-v1'}),text='ENGINEERING_FIXTURE：我还不清楚原子性'
  const j=await api(`/sessions/${s.id}/turns/${s.current_turn}/answers`,{requestId:crypto.randomUUID(),version:s.version,text})
  await until(async()=>{const job=await api('/jobs/'+j.id);assert.notEqual(job.state,'FAILED');return job.state==='COMPLETED'})
  const current=await api('/sessions/'+s.id),turn=current.turns.find(t=>t.id===s.current_turn)
  const feedback=await api(`/sessions/${s.id}/turns/${s.current_turn}/feedback`,{requestId:crypto.randomUUID(),type:'DIAGNOSIS_DISPUTE',
    targetHash:turn.feedbackTargets.DIAGNOSIS_DISPUTE,comment:'ENGINEERING_FIXTURE: not a real complaint or human label',allowEvaluation:true})
  const pending=await api('/sessions',{questionId:'volatile-v1'});await stop()
  const pendingJob=crypto.randomUUID(),outbox=crypto.randomUUID()
  await sql('seed-pending',`UPDATE training_session SET status='PROCESSING' WHERE id='${pending.id}'; INSERT INTO job(id,user_id,session_id,turn_id,request_id,request_hash,stage,state,created_at) VALUES('${pendingJob}','${owner}','${pending.id}','${pending.current_turn}','${crypto.randomUUID()}','fixture','DIAGNOSE','QUEUED',1); INSERT INTO outbox(id,job_id,stage,created_at) VALUES('${outbox}','${pendingJob}','DIAGNOSE',1)`)
  await cli('quality','export-feedback',['-File','reviews/queue.json'])
  const packet=JSON.parse(readFileSync(resolve(quality,'reviews/queue.json'),'utf8')),review=packet.items[0].reviewTemplate
  assert.equal(review.feedbackId,feedback.id)
  Object.assign(review,{conclusion:'CONFIRMED',labelStatus:'HUMAN_REVIEWED',reviewSource:'SELF',reason:'ENGINEERING_FIXTURE ONLY: synthetic declaration, not a real human label',
    referenceChecked:true,groupingChecked:true,allowedFollowupIds:['mechanism'],verdicts:Object.fromEntries(packet.items[0].feedback.snapshot.question.checkpoints.map(c=>[c,'UNCERTAIN']))})
  save(resolve(quality,'reviews/fixture.json'),[review])
  await cli('quality','import-reviews',['-File','reviews/fixture.json','-Reviewer','engineering-fixture'])
  save(resolve(quality,'release.json'),{datasetId:'c1-engineering-fixture',version:'v1',publisherAlias:'engineering-fixture',cases:[{feedbackId:feedback.id,reviewRevision:1}]})
  const published=(await cli('quality','publish',['-File','release.json'])).value
  save(resolve(quality,'plans/evaluation.json'),{requestId:crypto.randomUUID(),releaseId:published.releaseId,caseIds:[],repetitions:1,llmLimit:4,asrLimit:0})
  const created=(await cli('evaluation','create')).value
  const snapshot=JSON.parse(readFileSync(resolve(quality,created.snapshot),'utf8')),unit=snapshot.units[0].id
  const executed=(await cli('evaluation','execute',['-Run',created.runId,'-Unit',unit])).value
  assert.equal(executed.state,'COMPLETED');assert.equal(executed.llmCalls,0)
  const refused=await cli('evaluation','execute',['-Run',created.runId,'-Unit',unit],true);assert.notEqual(refused.code,0)
  const inspected=(await cli('evaluation','inspect',['-Run',created.runId])).value;assert.equal(inspected.llmCalls,0)
  const isolation=await sql('isolation',`SELECT state FROM job WHERE id='${pendingJob}'; SELECT sent_at FROM outbox WHERE id='${outbox}'; SELECT COUNT(*) FROM provider_call; SELECT state FROM eval_unit WHERE id='${unit}'`)
  assert.match(isolation,/QUEUED/);assert.match(isolation,/null/i);assert.match(isolation,/SUCCEEDED/)
  const result={kind:'ENGINEERING_FIXTURE',owner,releaseId:published.releaseId,runId:created.runId,unitId:unit,completed:true,replayRefused:true,
    actualHumanLabels:0,externalCalls:0,pendingJobUntouched:true,outboxUntouched:true,output:relative(root,out)}
  save(resolve(out,'result.json'),result);console.log(JSON.stringify(result,null,2))
}catch(error){save(resolve(out,'failure.json'),{kind:'ENGINEERING_FIXTURE',message:error.message});throw error}
finally{await stop()}
