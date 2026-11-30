// 验证评测进程中断后的恢复，可同时检查双候选配对。使用本机模型替身和工程声明。
import assert from 'node:assert/strict'
import {spawn} from 'node:child_process'
import {createServer} from 'node:http'
import {once} from 'node:events'
import {readFileSync,writeFileSync,mkdirSync,readdirSync,unlinkSync} from 'node:fs'
import {resolve,dirname,relative} from 'node:path'
import {fileURLToPath} from 'node:url'
const paired=process.argv.includes('--paired')
const root=resolve(dirname(fileURLToPath(import.meta.url)),'..')
const out=resolve(root,paired?'.data/evaluation-d/process-'+Date.now():'.data/evaluation-c2/process-'+Date.now())
mkdirSync(out,{recursive:true})
const quality=resolve(out,'quality'),jdk=process.env.JAVA_HOME||resolve(root,'.data/p0',readdirSync(resolve(root,'.data/p0')).find(n=>n.startsWith('zulu21')))
const java=resolve(jdk,'bin/java.exe'),jar=resolve(root,'server/target/blind-talk-0.1.0.jar')
const db='jdbc:h2:file:'+resolve(out,'db').replaceAll('\\','/')+';MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_ON_EXIT=FALSE;WRITE_DELAY=0'
const env={...process.env,JAVA_HOME:jdk,EVALUATION_OUTPUT:out}
const save=(path,value)=>{mkdirSync(dirname(path),{recursive:true});writeFileSync(path,typeof value==='string'?value:JSON.stringify(value,null,2))}
let sequence=0,active,server,paused,requests=0,owner='',runId=''
function launch(name,exe,args) {
  const child=spawn(exe,args,{cwd:root,env,windowsHide:true,stdio:['ignore','pipe','pipe']});active=child
  let output='';child.stdout.on('data',d=>output+=d);child.stderr.on('data',d=>output+=d)
  const log=resolve(out,`c2-${++sequence}-${name}.log`)
  return {child,done:once(child,'exit').then(([code,signal])=>{save(log,output);if(active===child)active=null;return {code,signal,output,log}})}
}
async function checked(process){const result=await process.done;assert.equal(result.code,0,relative(root,result.log));return result}
function args(command,extra=[]) {
  return ['-jar',jar,'--spring.main.web-application-type=none','--spring.profiles.active=demo',`--spring.datasource.url=${db}`,`--blind.quality-dir=${quality}`,
    `--blind.evaluation-command=${command}`,`--blind.evaluation-owner=${owner}`,'--blind.ai-mode=remote',`--blind.llm-url=http://127.0.0.1:${server.address().port}/chat`,
    '--blind.llm-key=ENGINEERING_FIXTURE','--blind.llm-model=deepseek-flash','--blind.evaluation-lease-ms=3000','--blind.evaluation-backoff-ms=100',...extra]
}
async function cli(command,extra=[]) {const result=await checked(launch(command,java,args(command,extra)));return JSON.parse(result.output.match(/Evaluation result: (.+)/)[1])}
const snapshot=value=>JSON.parse(readFileSync(resolve(quality,value.snapshot),'utf8'))
async function until(fn){const end=Date.now()+30000;while(!fn()){if(Date.now()>end)throw Error('fixture deadline');await new Promise(r=>setTimeout(r,50))}}
try {
  await checked(launch('seed',process.execPath,['scripts/verify-evaluation-ledger.mjs']))
  const seed=JSON.parse(readFileSync(resolve(out,'result.json'),'utf8'));save(resolve(out,'seed-result.json'),seed);owner=seed.owner
  const manifest=JSON.parse(readFileSync(resolve(quality,`datasets/${owner}/c1-engineering-fixture/v1/manifest.json`),'utf8')),text=manifest.cases[0].input.answer
  server=createServer((req,res)=>{let body='';req.on('data',d=>body+=d);req.on('end',()=>{
    JSON.parse(body);requests++
    if(requests===2){paused=res;return}
    const content=JSON.stringify({findings:[{checkpoint:'可见性与原子性',verdict:'UNCERTAIN',quote:text}],followupId:'mechanism',feedback:'ENGINEERING_FIXTURE'})
    res.writeHead(200,{'Content-Type':'application/json'});res.end(JSON.stringify({choices:[{message:{content}}]}))
  })})
  server.listen(0,'127.0.0.1');await once(server,'listening')
  save(resolve(quality,'plans/recovery.json'),{requestId:crypto.randomUUID(),releaseId:seed.releaseId,caseIds:[],repetitions:2,llmLimit:6,asrLimit:0,paired})
  const created=await cli('create',['--blind.evaluation-file=plans/recovery.json']);runId=created.runId
  const units=snapshot(created).units
  await cli('execute',[`--blind.evaluation-run=${runId}`,`--blind.evaluation-unit=${units[0].id}`,'--blind.evaluation-live=true']);assert.equal(requests,1)
  const crash=launch('crashed-resume',java,args('resume',[`--blind.evaluation-run=${runId}`,'--blind.evaluation-live=true']))
  await until(()=>requests===2);crash.child.kill();const killed=await crash.done;assert.notEqual(killed.code,0);paused.destroy()
  await new Promise(r=>setTimeout(r,3200))
  const recovered=await cli('resume',[`--blind.evaluation-run=${runId}`,'--blind.evaluation-live=true']);const recoveredData=snapshot(recovered)
  const recoveredRequests=paired?4:2,planned=paired?4:2,finalRequests=recoveredRequests+1
  assert.equal(recovered.state,'INCOMPLETE');assert.equal(requests,recoveredRequests)
  assert.equal(recoveredData.units.filter(u=>u.state==='SUCCEEDED').length,planned-1)
  const unknown=recoveredData.units.find(u=>u.state==='UNKNOWN');assert.ok(unknown)
  const firstReport=await cli('report',[`--blind.evaluation-run=${runId}`,`--blind.evaluation-request=report-before-${crypto.randomUUID()}`])
  const before=JSON.parse(readFileSync(resolve(quality,firstReport.path),'utf8'));assert.equal(before.plannedUnits,planned);assert.equal(before.states.UNKNOWN,1)
  if(paired){assert.equal(before.completePairs,1);assert.equal(before.pairing.incompletePairs,1)}
  const operation=crypto.randomUUID(),retryArgs=[`--blind.evaluation-run=${runId}`,`--blind.evaluation-unit=${unknown.id}`,`--blind.evaluation-expected-attempt=${unknown.current_attempt_id}`,
    `--blind.evaluation-request=${operation}`,'--blind.evaluation-reason=ENGINEERING_FIXTURE explicit retry after process termination']
  await cli('retry-unknown',retryArgs);await cli('retry-unknown',retryArgs);assert.equal(requests,recoveredRequests)
  const finished=await cli('resume',[`--blind.evaluation-run=${runId}`,'--blind.evaluation-live=true']);assert.equal(finished.state,'COMPLETED');assert.equal(requests,finalRequests)
  const finishedData=snapshot(finished);assert.equal(finishedData.attempts.length,finalRequests);assert.equal(finishedData.calls.filter(c=>c.result==='UNKNOWN').length,1)
  assert.equal(finishedData.retryRequests.length,1)
  const report=await cli('report',[`--blind.evaluation-run=${runId}`,`--blind.evaluation-request=report-after-${crypto.randomUUID()}`])
  const reportPath=resolve(quality,report.path);assert.ok(reportPath.startsWith(quality));const bytes=readFileSync(reportPath),data=JSON.parse(bytes)
  assert.equal(data.states.SUCCEEDED,planned);assert.equal(data.calls.length,finalRequests)
  assert.equal(data.completePairs,paired?2:0);assert.equal(data.quality.engineeringFixtureUnits,planned)
  assert.equal(new Set(finishedData.units.map(u=>u.input_hash)).size,1)
  unlinkSync(reportPath);await cli('export-report',[`--blind.evaluation-report=${report.reportId}`]);assert.deepEqual(readFileSync(reportPath),bytes);assert.equal(requests,finalRequests)
  const h2root=resolve(root,'.maven/repository/com/h2database/h2'),version=readdirSync(h2root).find(n=>/^\d/.test(n))
  const isolation=await checked(launch('isolation',java,['-cp',resolve(h2root,version,`h2-${version}.jar`),'org.h2.tools.Shell','-url',db,'-user','sa','-password','','-sql',
    `SELECT state FROM job WHERE created_at=1; SELECT sent_at FROM outbox WHERE created_at=1; SELECT COUNT(*) FROM provider_call WHERE eval_run_id='${runId}'; SELECT COUNT(*) FROM provider_call WHERE scope='TRAINING'`]))
  assert.match(isolation.output,/QUEUED/);assert.match(isolation.output,/null/i)
  assert.match(isolation.output,new RegExp('COUNT\\(\\*\\)\\r?\\n'+finalRequests+'\\b'))
  const result={kind:'ENGINEERING_FIXTURE',runId,recoveredAfterProcessTermination:true,successfulUnitNotRepeated:true,unknownNotAutomaticallyResent:true,
    paired,plannedUnits:planned,completePairs:data.completePairs,explicitRetryRequests:1,attempts:finalRequests,reservedCalls:finalRequests,
    controlledHttpRequests:requests,unknownHistoryRetained:true,reportRebuiltWithoutModel:true,
    reportId:report.reportId,firstReportId:firstReport.reportId,pendingJobUntouched:true,outboxUntouched:true,realProviderCalls:0,actualHumanLabels:0,output:relative(root,out)}
  save(resolve(out,'result.json'),result);console.log(JSON.stringify(result,null,2))
}catch(error){save(resolve(out,'failure.json'),{message:error.message,runId,controlledHttpRequests:requests});throw error}
finally {
  if(active&&active.exitCode===null){active.kill();await once(active,'exit')}
  if(server){server.closeAllConnections();await new Promise(resolve=>server.close(resolve))}
}
