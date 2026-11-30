import { performance } from 'node:perf_hooks'
import { writeFile, mkdir } from 'node:fs/promises'
const base=process.env.BASE_URL || 'http://127.0.0.1:8088/api'
const concurrency=Number(process.env.CONCURRENCY || 10)
if(!Number.isInteger(concurrency)||concurrency<1||concurrency>50) throw new Error('CONCURRENCY must be 1..50')
async function request(token,path,body) {
  const response=await fetch(base+path,{method:body?'POST':'GET',headers:{Authorization:`Bearer ${token}`,'Content-Type':'application/json'},body:body?JSON.stringify(body):undefined})
  const data=await response.json();if(!response.ok)throw new Error(`${response.status}: ${JSON.stringify(data)}`);return data
}
const clients=[]
for(let i=0;i<concurrency;i++) {
  const {token}=await request('','/auth/register',{username:`load_${Date.now()}_${i}`,password:'load-test-password'})
  const session=await request(token,'/sessions',{questionId:'volatile-v1'});clients.push({token,session})
}
const started=performance.now()
const results=await Promise.all(clients.map(async({token,session})=>{
  const begin=performance.now()
  const job=await request(token,`/sessions/${session.id}/turns/${session.current_turn}/answers`,{requestId:crypto.randomUUID(),version:0,text:'两个线程读和写可以交错，最终都写回 6'})
  const submitMs=performance.now()-begin,deadline=Date.now()+180000
  let result
  do {
    await new Promise(r=>setTimeout(r,250));result=await request(token,`/jobs/${job.id}`)
    if(result.state==='FAILED')throw new Error(result.last_error)
    if(Date.now()>deadline)throw new Error('Completion deadline exceeded')
  }while(result.state!=='COMPLETED')
  return {submitMs,completionMs:performance.now()-begin,queueMs:result.started_at-result.created_at,asrMs:result.asr_ms,diagnosisMs:result.diagnosis_ms}
}))
const percentile=(key,p)=>results.map(r=>r[key]).sort((a,b)=>a-b)[Math.ceil(results.length*p)-1]
const report={concurrency,config:await request(clients[0].token,'/config'),totalMs:performance.now()-started,submitP95Ms:percentile('submitMs',.95),completionP95Ms:percentile('completionMs',.95),results}
await mkdir(new URL('../.data/',import.meta.url),{recursive:true})
await writeFile(new URL('../.data/load-result.json',import.meta.url),JSON.stringify(report,null,2))
console.log(JSON.stringify(report,null,2))
