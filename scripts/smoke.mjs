import { performance } from 'node:perf_hooks'
const base=process.env.BASE_URL || 'http://127.0.0.1:8088/api'
let token=''
async function request(path,body) {
  const response=await fetch(base+path,{method:body?'POST':'GET',headers:{'Content-Type':'application/json',Authorization:`Bearer ${token}`},body:body?JSON.stringify(body):undefined})
  const data=await response.json()
  if(!response.ok) throw new Error(`${response.status} ${JSON.stringify(data)}`)
  return data
}
token=(await request('/auth/register',{username:'smoke_'+Date.now(),password:'smoke-test-password'})).token
const questions=await request('/questions')
if(questions.length!==15) throw new Error('Expected 15 questions')
let session=await request('/sessions',{questionId:'volatile-v1'})
const started=performance.now(),latencies=[]
for(let round=0;round<4 && session.status!=='COMPLETED';round++) {
  const input={requestId:crypto.randomUUID(),version:session.version,text:'我还不能解释这个问题'}
  const path=`/sessions/${session.id}/turns/${session.current_turn}/answers`
  const submitted=performance.now(),job=await request(path,input)
  latencies.push(performance.now()-submitted)
  const duplicate=await request(path,input)
  if(job.id!==duplicate.id) throw new Error('Idempotency failed')
  const deadline=Date.now()+120000
  do {
    await new Promise(resolve=>setTimeout(resolve,250))
    session=await request(`/sessions/${session.id}`)
    if(session.status==='FAILED') throw new Error(JSON.stringify(session.jobs))
    if(Date.now()>deadline) throw new Error('Task timeout')
  } while(session.status==='PROCESSING')
}
if(session.status!=='COMPLETED' || session.turns.length!==4) throw new Error('Incomplete training')
const reviews=await request('/reviews')
if(reviews.filter(r=>r.source_session===session.id).length!==1) throw new Error('Review duplication')
console.log(JSON.stringify({sessionId:session.id,rounds:session.turns.length,submitMs:latencies,totalMs:performance.now()-started,jobs:session.jobs},null,2))
