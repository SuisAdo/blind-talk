<script setup>
// 训练工作台主页面：组织题库、逐轮作答、录音上传、失败恢复与历史记录。
// 通过 /api 读取数据库快照并订阅 SSE，组合反馈面板和复练对照；页面不自行推进后端轮次。
import { computed, onMounted, onUnmounted, ref } from 'vue'
import ReviewComparison from './ReviewComparison.vue'
import FeedbackPanel from './FeedbackPanel.vue'
const account=ref(JSON.parse(localStorage.getItem('blind-account') || 'null'))
const page=ref('questions'), questions=ref([]), sessions=ref([]), reviews=ref([]), session=ref(null)
const category=ref('全部'), username=ref(''), password=ref(''), register=ref(false), error=ref(''), busy=ref(false)
const answer=ref(''), config=ref({demo:true}), audioId=ref(null), recording=ref(false), elapsed=ref(0), preview=ref('')
const pending=ref(null), playback=ref(''), recordedBlob=ref(null), uploading=ref(false), failedJobs=ref([]), onlyFailed=ref(false), callSummary=ref([])
let uploadRequest=null, audioOwner=null
const visibleSessions=computed(()=>onlyFailed.value?sessions.value.filter(s=>failedJobs.value.some(j=>j.session_id===s.id)):sessions.value)
const jobLabel=computed(()=>{const j=activeJob.value;if(!j)return '等待处理';if(j.wait_reason==='CIRCUIT_OPEN')return j.last_error;if(j.wait_reason==='RATE_LIMITED')return '请求较多，等待处理';if(j.wait_reason==='LIMITER_UNAVAILABLE')return '调用服务暂不可用，等待恢复';if(j.wait_reason==='SHUTDOWN_RELEASED')return '服务重启中，任务将自动继续';if(j.wait_reason==='AUTO_RETRY')return '处理暂时失败，等待自动重试';return j.state==='QUEUED'?(j.stage==='ASR'?'等待转写':'等待诊断'):(j.stage==='ASR'?'正在转写录音':'正在诊断并准备追问')})
let streamController, recorder, microphone, recordTimer, restoreTimer
const turn=computed(()=>session.value?.turns.find(t=>t.id===session.value.current_turn))
const activeJob=computed(()=>session.value?.jobs.find(j=>j.turn_id===session.value.current_turn))
const visibleQuestions=computed(()=>questions.value.filter(q=>category.value==='全部'||q.category===category.value))
const statusNames={WAITING:'等待作答',PROCESSING:'正在处理',FAILED:'处理失败',COMPLETED:'训练完成'}
async function api(path,options={}) {
  const headers={Authorization:`Bearer ${account.value?.token || ''}`,...options.headers}
  if(options.body && !(options.body instanceof FormData)) headers['Content-Type']='application/json'
  const response=await fetch(`/api${path}`,{...options,headers})
  if(!response.ok) { const data=await response.json().catch(()=>({message:'请求失败'}));const e=new Error(data.message);e.status=response.status;throw e }
  return response.status===204 ? null : response.json()
}
async function perform(action) { error.value='';busy.value=true;try{await action()}catch(e){if(e.name!=='AbortError')error.value=e.message}finally{busy.value=false} }
async function authenticate() {
  await perform(async()=>{account.value=await api(`/auth/${register.value?'register':'login'}`,{method:'POST',body:JSON.stringify({username:username.value,password:password.value})});localStorage.setItem('blind-account',JSON.stringify(account.value));password.value='';await load()})
}
async function load() {
  const user=account.value?.userId
  const result=await Promise.all([api('/questions'),api('/sessions'),api('/reviews'),api('/config'),api('/jobs/failed')])
  if(account.value?.userId===user) {
    [questions.value,sessions.value,reviews.value,config.value,failedJobs.value]=result
  }
}
function disconnect() { streamController?.abort();streamController=null;clearTimeout(restoreTimer) }
function resetAudio() { audioId.value=null;recordedBlob.value=null;uploadRequest=null;audioOwner=null;if(preview.value) URL.revokeObjectURL(preview.value);preview.value='' }
function stopRecording() { if(recorder?.state==='recording') recorder.stop();clearInterval(recordTimer);microphone?.getTracks().forEach(t=>t.stop());recording.value=false }
function logout() {
  error.value='';onlyFailed.value=false
  disconnect();stopRecording();resetAudio()
  if(playback.value)URL.revokeObjectURL(playback.value)
  playback.value='';pending.value=null;callSummary.value=[];failedJobs.value=[]
  account.value=null;session.value=null;page.value='questions'
  questions.value=[];sessions.value=[];reviews.value=[]
  localStorage.removeItem('blind-account')
}
function pendingKey() { return `blind-pending-${account.value?.userId}-${session.value?.id}` }
function applySnapshot(value) {
  if(session.value?.id===value.id && value.version<session.value.version)return
  const changed=session.value?.id!==value.id||session.value?.current_turn!==value.current_turn
  session.value=value
  if(changed) { answer.value='';resetAudio() }
  pending.value=JSON.parse(localStorage.getItem(pendingKey()) || 'null')
  if(pending.value && (value.status!=='WAITING'||pending.value.turnId!==value.current_turn)) { localStorage.removeItem(pendingKey());pending.value=null }
}
async function refreshFeedback({sessionId,token}) {
  if(session.value?.id!==sessionId||account.value?.token!==token)return
  try {
    const value=await api(`/sessions/${sessionId}`)
    if(session.value?.id===sessionId&&account.value?.token===token)applySnapshot(value)
  } catch(e) {if(session.value?.id===sessionId&&account.value?.token===token)error.value=e.message}
}
async function openSession(id) {
  disconnect();stopRecording();resetAudio();answer.value='';callSummary.value=[]
  const controller=new AbortController()
  streamController=controller
  const value=await api(`/sessions/${id}`,{signal:controller.signal})
  if(streamController!==controller||controller.signal.aborted)return
  applySnapshot(value);page.value='training'
  if(value.status!=='COMPLETED')subscribe(id,controller)
}
function isCurrentSession(id,controller) {
  return !!controller && streamController===controller && !controller.signal.aborted
    && page.value==='training' && session.value?.id===id && !!account.value
}
function reconnect(id,controller) {
  if(!isCurrentSession(id,controller))return
  restoreTimer=setTimeout(async()=>{
    try {
      const value=await api(`/sessions/${id}`,{signal:controller.signal})
      if(!isCurrentSession(id,controller))return
      applySnapshot(value)
      if(value.status==='COMPLETED'){disconnect();return}
      subscribe(id,controller)
    } catch(e) {
      if([401,403,404].includes(e.status) && isCurrentSession(id,controller)) {
        error.value=e.message
        disconnect()
        return
      }
      reconnect(id,controller)
    }
  },2000)
}
async function subscribe(id,controller) {
  if(!isCurrentSession(id,controller))return
  try {
    const response=await fetch(`/api/sessions/${id}/events`,{headers:{Authorization:`Bearer ${account.value.token}`},signal:controller.signal})
    if(!response.ok || !response.body) throw new Error('进度连接中断')
    const reader=response.body.getReader(),decoder=new TextDecoder();let buffer=''
    while(true) {
      const {done,value}=await reader.read();if(done) break
      buffer+=decoder.decode(value,{stream:true}).replace(/\r/g,'')
      let index
      while((index=buffer.indexOf('\n\n'))>=0) {
        const event=buffer.slice(0,index);buffer=buffer.slice(index+2)
        const data=event.split('\n').filter(l=>l.startsWith('data:')).map(l=>l.slice(5).trimStart()).join('\n')
        if(data && isCurrentSession(id,controller)) {
          applySnapshot(JSON.parse(data))
          if(session.value.status==='COMPLETED'){disconnect();return}
        }
      }
    }
  } catch(e) { if(controller.signal.aborted) return }
  reconnect(id,controller)
}
async function start(questionId,reviewId=null) { await perform(async()=>{const result=await api('/sessions',{method:'POST',body:JSON.stringify({questionId,reviewId})});await openSession(result.id)}) }
async function submit() {
  await perform(async()=>{
    const id=session.value.id, controller=streamController, key=pendingKey()
    if(!pending.value) {
      pending.value={turnId:turn.value.id,requestId:crypto.randomUUID(),version:session.value.version,text:audioId.value?null:answer.value,audioId:audioId.value}
      localStorage.setItem(key,JSON.stringify(pending.value))
    }
    const {turnId,...payload}=pending.value
    try {
      await api(`/sessions/${id}/turns/${turnId}/answers`,{method:'POST',body:JSON.stringify(payload)})
      localStorage.removeItem(key)
      if(!isCurrentSession(id,controller))return
      pending.value=null
      const value=await api(`/sessions/${id}`,{signal:controller.signal})
      if(isCurrentSession(id,controller))applySnapshot(value)
    } catch(e) {
      if([400,409,413].includes(e.status)) {
        localStorage.removeItem(key)
        if(isCurrentSession(id,controller)) {
          pending.value=null
          const value=await api(`/sessions/${id}`,{signal:controller.signal})
          if(isCurrentSession(id,controller))applySnapshot(value)
        }
      }
      throw e
    }
  })
}
async function record() {
  if(recording.value) {stopRecording();return}
  await perform(async()=>{
    const ownerUser=account.value?.userId, expectedSession=session.value?.id
    resetAudio();microphone=await navigator.mediaDevices.getUserMedia({audio:true})
    if(account.value?.userId!==ownerUser||session.value?.id!==expectedSession||page.value!=='training'){microphone.getTracks().forEach(t=>t.stop());return}
    const type=['audio/webm','audio/mp4','audio/ogg'].find(t=>MediaRecorder.isTypeSupported(t))
    recorder=new MediaRecorder(microphone,type?{mimeType:type}:undefined);const parts=[]
    recorder.ondataavailable=e=>{if(e.data.size)parts.push(e.data)}
    const ownerSession=session.value.id,ownerTurn=turn.value.id
    recorder.onstop=()=>perform(async()=>{
      if(account.value?.userId!==ownerUser||page.value!=='training'||session.value?.id!==ownerSession||turn.value?.id!==ownerTurn) return
      const blob=new Blob(parts,{type:recorder.mimeType});preview.value=URL.createObjectURL(blob)
      recordedBlob.value=blob;uploadRequest=crypto.randomUUID();audioOwner={session:ownerSession,turn:ownerTurn,user:account.value?.userId};
      await uploadRecording()
    })
    recording.value=true;elapsed.value=0;recorder.start()
    recordTimer=setInterval(()=>{elapsed.value++;if(elapsed.value>=295)stopRecording()},1000)
  })
}
async function uploadRecording() {
  if(!recordedBlob.value||!audioOwner)return
  const owner=audioOwner,request=uploadRequest,blob=recordedBlob.value
  uploading.value=true
  try {
    const form=new FormData();form.append('file',blob,'answer');form.append('requestId',request)
    const uploaded=await api('/audio',{method:'POST',body:form})
    if(audioOwner===owner&&account.value?.userId===owner.user&&session.value?.id===owner.session&&turn.value?.id===owner.turn)audioId.value=uploaded.id
  } finally { uploading.value=false }
}
async function retryJob(job) {
  const id=session.value.id,controller=streamController
  await perform(async()=>{await api('/jobs/'+job.id+'/retry',{method:'POST'});const value=await api('/sessions/'+id);if(isCurrentSession(id,controller))applySnapshot(value)})
}
async function showCalls(job) {
  const id=session.value.id,user=account.value?.userId
  await perform(async()=>{const rows=await api('/jobs/'+job.id+'/calls');if(session.value?.id===id&&account.value?.userId===user)callSummary.value=rows})
}
async function listen(id) {
  await perform(async()=>{
    const owner=account.value?.userId,training=session.value?.id
    const response=await fetch(`/api/audio/${id}`,{headers:{Authorization:`Bearer ${account.value.token}`}})
    if(!response.ok) throw new Error('无法读取录音')
    const blob=await response.blob()
    if(account.value?.userId!==owner||session.value?.id!==training)return
    if(playback.value) URL.revokeObjectURL(playback.value)
    playback.value=URL.createObjectURL(blob)
  })
}
async function navigate(target) { disconnect();stopRecording();page.value=target;await perform(load) }
function diagnosis(text) { try{return JSON.parse(text)}catch{return null} }
function transcriptHints(item) { return diagnosis(item.transcript_hints)?.hints || [] }
function displayedFeedback(item) {
  const route=diagnosis(item.routing_decision)
  return route && !['MODEL_SUGGESTION','COMPLETED'].includes(route.reason) ? route.message : diagnosis(item.diagnosis)?.feedback
}
onMounted(()=>{if(account.value)perform(load)})
onUnmounted(()=>{disconnect();stopRecording();resetAudio();if(playback.value)URL.revokeObjectURL(playback.value)})
</script>

<template>
  <div class="app-shell">
    <header><a class="brand" href="#" @click.prevent="account&&navigate('questions')"><span class="brand-mark">讲</span><span>盲讲训练场<small>把理解讲清楚</small></span></a><div v-if="account" class="account">{{account.username}}<button class="quiet" @click="logout">退出</button></div></header>
    <p v-if="error" class="error" role="alert">{{error}}</p>
    <main v-if="!account" class="login-layout">
      <section><p class="eyebrow">JAVA INTERVIEW PRACTICE</p><h1>合上答案，<br>讲一遍你的理解。</h1><p class="lead">从一道问题开始。说清原理，接受追问，再用一道新题验证自己。</p><div class="steps"><span>01 独立回答</span><span>02 针对追问</span><span>03 次日复练</span></div></section>
      <form class="card auth-form" @submit.prevent="authenticate"><h2>{{register?'创建练习账号':'继续你的训练'}}</h2><label>用户名<input v-model="username" autocomplete="username" minlength="3" maxlength="40" required></label><label>密码<input v-model="password" type="password" :autocomplete="register?'new-password':'current-password'" minlength="8" maxlength="60" required></label><button class="primary" :disabled="busy">{{busy?'请稍候':register?'注册并进入':'登录'}}</button><button type="button" class="quiet" @click="register=!register">{{register?'已有账号，登录':'第一次来，创建账号'}}</button></form>
    </main>
    <template v-else>
      <nav><button v-for="tab in [{id:'questions',label:'开始练习'},{id:'history',label:'训练记录'},{id:'reviews',label:'复练计划'}]" :key="tab.id" :class="{selected:page===tab.id}" @click="navigate(tab.id)">{{tab.label}}</button></nav>
      <div v-if="config.demo" class="notice">本地演示模式 · 诊断用于验证流程，未连接真实 AI。volatile 题包含两种示例追问分支。</div>
      <main v-if="page==='questions'"><p class="eyebrow">今天，讲清一个知识点</p><h1>你想从哪里开始？</h1><p class="lead">每场包含主问题、最多两次追问和一道变式题。</p><div class="filters"><button v-for="item in ['全部','集合','并发','数据库']" :class="{selected:category===item}" @click="category=item">{{item}}</button></div><div class="question-grid"><article class="card question" v-for="q in visibleQuestions" :key="q.id"><span class="tag">{{q.category}}</span><h2>{{q.title}}</h2><button class="text-button" :disabled="busy" @click="start(q.id)">开始盲讲 →</button></article></div></main>
      <main v-else-if="page==='training'&&session" class="workspace"><section><p class="eyebrow">{{session.title}}</p><div class="row"><h1>{{session.status==='COMPLETED'?'这一场，完成了。':`第 ${turn.turn_number} 轮`}}</h1><span class="tag">{{statusNames[session.status]}}</span></div><div v-if="session.status!=='COMPLETED'" class="card answer-card"><p class="question-prompt">{{turn.prompt_text}}</p><template v-if="session.status==='WAITING'"><label for="answer">用自己的话回答</label><textarea id="answer" v-model="answer" placeholder="先讲结论，再举一个执行过程或例子……" maxlength="12000" :disabled="!!pending||!!audioId||recording"></textarea><p v-if="pending" class="notice">上一提交尚未确认，重试会发送已保存的原内容。</p><audio v-if="preview" :src="preview" controls></audio><p v-if="uploading">正在上传录音…</p><button v-if="recordedBlob&&!audioId&&!uploading" :disabled="busy" @click="perform(uploadRecording)">重新上传录音</button><div class="row actions"><button class="primary" :disabled="busy||recording||uploading||(recordedBlob&&!audioId)||(!pending&&!audioId&&!answer.trim())" @click="submit">{{pending?'确认上次提交':'提交本轮回答'}}</button><button v-if="!config.demo" :disabled="busy||uploading||!!pending" @click="record">{{recording?`结束录音 ${elapsed}s`:'录音回答'}}</button><button v-if="audioId" class="quiet" @click="resetAudio">改用文字</button></div></template><template v-else-if="session.status==='PROCESSING'"><div class="processing"><span class="dot"></span>{{jobLabel}}</div><p v-if="activeJob?.next_run>Date.now()">预计 {{new Date(activeJob.next_run).toLocaleTimeString()}} 后继续处理。</p><p>进度会自动更新，可以离开后从训练记录继续。</p></template><template v-else><p>{{activeJob?.last_error}}</p><p v-if="activeJob?.recovery_action==='WAIT_BUDGET'">今日调用预算已用完，{{new Date(activeJob.next_run).toLocaleString()}} 后可重试。</p><p v-if="activeJob?.recovery_action==='CONFIGURE_RETRY'">请检查服务配置或诊断结果后再重试。</p><button v-if="activeJob?.can_retry" class="primary" :disabled="busy" @click="retryJob(activeJob)">从本阶段重试</button><button v-if="activeJob?.recovery_action==='RESTART'" @click="start(session.question_id)">重新开始同题训练</button></template></div><div v-else class="card completion"><h2>{{ session.reviewComparison ? '这次复练已完成' : '复练任务已安排到明天' }}</h2><p>{{ session.reviewComparison ? '下一次安排可在复练计划查看。' : '回顾你被追问的地方，下一次尝试独立推演。' }}</p><button class="primary" @click="navigate('reviews')">查看复练计划</button></div><ReviewComparison v-if="session.reviewComparison" :comparison="session.reviewComparison" />
        <section class="timeline"><h2>这次训练的轨迹</h2><button v-if="activeJob" class="quiet" @click="showCalls(activeJob)">查看本轮调用记录</button><div v-if="callSummary.length" class="card"><p v-for="c in callSummary" :key="c.id">{{c.provider}} · {{c.model_name}} · {{c.repair_call?'修复调用':'首次调用'}} · {{c.result==='SUCCESS'?'请求成功':c.result==='FAILED'?'请求失败':'结果未知'}} · {{c.elapsed_ms??'—'}} ms</p></div><article class="card" v-for="item in session.turns.filter(t=>t.diagnosis||t.transcript||t.audio_id||t.answer_text)" :key="item.id"><span class="tag">第 {{item.turn_number}} 轮 · {{item.kind==='TRANSFER'?'变式验证':'理解诊断'}}</span><h3>{{item.prompt_text}}</h3><button v-if="session.jobs.some(j=>j.turn_id===item.id)" class="quiet" @click="showCalls(session.jobs.find(j=>j.turn_id===item.id))">查看这轮调用记录</button><blockquote>{{item.transcript||item.answer_text||'录音已提交，等待转写'}}</blockquote><p v-for="hint in transcriptHints(item)" :key="hint.start" class="notice">识别提示（未确认）：“{{hint.original}}”可能是“{{hint.candidate}}”。原转写保留，请回听确认。</p><button v-if="item.audio_id" class="quiet" @click="listen(item.audio_id)">回听原录音</button><template v-if="diagnosis(item.diagnosis)"><p>{{displayedFeedback(item)}}</p><div class="finding" v-for="f in diagnosis(item.diagnosis).findings"><strong>{{f.checkpoint}} · {{ {CORRECT:'已说明',MISSING:'待补充',WRONG:'需纠正',UNCERTAIN:'需澄清'}[f.verdict] }}</strong><q>{{f.quote}}</q></div></template><FeedbackPanel :key="account.userId+session.id+item.id" :turn="item" :session-id="session.id" :token="account.token" @changed="refreshFeedback" /></article></section></section><aside class="card"><h2>回答时试试</h2><p>说出你的结论。</p><p>把过程拆成几步。</p><p>给出一个具体例子。</p><hr><p>回答会保存在账号下。刷新页面后，可从训练记录继续。</p><audio v-if="playback" :src="playback" controls autoplay></audio></aside></main>
      <main v-else-if="page==='history'"><p class="eyebrow">每次推演，都有迹可循</p><h1>训练记录</h1><label><input type="checkbox" v-model="onlyFailed">只看需要处理的训练</label><p v-if="!visibleSessions.length" class="empty">{{onlyFailed?'目前没有需要处理的训练。':'还没有训练，选择一道题开始。'}}</p><div class="record card" v-for="s in visibleSessions" :key="s.id"><div><span class="tag">{{statusNames[s.status]}}</span><h2>{{s.title}}</h2><small>{{new Date(s.created_at).toLocaleString()}}</small></div><button @click="perform(()=>openSession(s.id))">{{s.status==='COMPLETED'?'回顾':'继续训练'}}</button></div></main>
      <main v-else-if="page==='reviews'"><p class="eyebrow">隔一天，再讲一次</p><h1>复练计划</h1><p v-if="!reviews.length" class="empty">完成一场训练后，这里会生成复练任务。</p><div class="record card" v-for="r in reviews" :key="r.id"><div><span class="tag">{{r.state==='COMPLETED'?'已完成':'待复练'}}</span><h2>{{r.title}}</h2><label>计划日期 <input type="date" :value="r.due_date" :disabled="r.state==='COMPLETED'" @change="perform(async()=>{await api(`/reviews/${r.id}`,{method:'PATCH',body:JSON.stringify({date:$event.target.value})});await load()})"></label></div><button v-if="r.state==='PENDING'" @click="start(r.question_id,r.id)">{{r.active_session?'继续复练':'开始复练'}}</button><button v-else @click="perform(()=>openSession(r.completed_session))">回顾结果</button></div></main>
    </template>
    <footer>盲讲训练场 · 从表达中找到下一次练习的起点</footer>
  </div>
</template>
