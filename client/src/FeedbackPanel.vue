<script setup>
// 单轮回答的反馈面板：提交转写、诊断或重复追问问题，并回看证据及许可状态。
// 嵌入 App.vue，通过后端反馈接口保存；不会修改原回答或重新触发模型。
import { computed, onUnmounted, ref } from 'vue'
const props=defineProps({turn:Object,sessionId:String,token:String})
const emit=defineEmits(['changed'])
const names={TRANSCRIPT_ERROR:'转写不对',DIAGNOSIS_DISPUTE:'诊断有疑问',REPEATED_FOLLOWUP:'追问重复'}
const statusNames={PENDING:'尚未复核',CONFIRMED:'问题已确认',REJECTED:'问题未确认',NEEDS_CONTEXT:'需要更多信息'}
const opened=ref(false),draft=ref(null),pending=ref(null),busy=ref(false),error=ref(''),conflict=ref(false)
const detail=ref(null),items=ref(null),cursor=ref(null)
const controllers=new Set();let active=true
const available=computed(()=>Object.keys(props.turn.feedbackTargets||{}))
const records=computed(()=>items.value||props.turn.feedbacks||[])
async function request(path,options={}) {
  const controller=new AbortController();controllers.add(controller)
  try {
    const response=await fetch(`/api${path}`,{...options,signal:controller.signal,headers:{Authorization:`Bearer ${props.token}`,'Content-Type':'application/json'}})
    const data=await response.json()
    if(!response.ok){const e=new Error(data.message||'反馈暂时无法处理');e.status=response.status;throw e}
    return data
  } finally {controllers.delete(controller)}
}
function changed(){emit('changed',{sessionId:props.sessionId,token:props.token})}
function open() {
  if(!draft.value)draft.value={type:available.value[0],targets:{...props.turn.feedbackTargets},transcript:props.turn.transcript||'',span:null,comment:'',suggestion:'',allowEvaluation:false}
  opened.value=true;error.value=''
}
function selection(event) {
  if(pending.value)return
  const {selectionStart:start,selectionEnd:end,value}=event.target
  draft.value.span=end>start?{start,end,quote:value.slice(start,end)}:null
}
function updateTarget() {
  draft.value.targets={...props.turn.feedbackTargets};draft.value.transcript=props.turn.transcript||''
  draft.value.span=null;conflict.value=false;error.value=''
}
async function submit() {
  busy.value=true;error.value=''
  if(!pending.value)pending.value={requestId:crypto.randomUUID(),type:draft.value.type,targetHash:draft.value.targets[draft.value.type],span:draft.value.span,comment:draft.value.comment,suggestion:draft.value.suggestion,allowEvaluation:draft.value.allowEvaluation}
  try {
    const result=await request(`/sessions/${props.sessionId}/turns/${props.turn.id}/feedback`,{method:'POST',body:JSON.stringify(pending.value)})
    if(!active)return
    detail.value=result;pending.value=null;draft.value=null;opened.value=false;items.value=null;cursor.value=null;changed()
  } catch(e) {
    if(!active)return
    if(e.status===409){pending.value=null;conflict.value=true;changed()}
    else if(e.status===400)pending.value=null
    error.value=e.message
  } finally {if(active)busy.value=false}
}
async function show(id) {
  error.value='';busy.value=true
  try {const value=await request(`/feedback/${id}`);if(active)detail.value=value}
  catch(e){if(active)error.value=e.message}finally{if(active)busy.value=false}
}
async function permission() {
  busy.value=true;error.value='';const id=detail.value.id
  try {
    const value=await request(`/feedback/${id}/evaluation-permission`,{method:'PATCH',body:JSON.stringify({version:detail.value.version,allowEvaluation:!detail.value.allowEvaluation})})
    if(active){detail.value=value;items.value=null;cursor.value=null;changed()}
  } catch(e) {
    if(active){if(e.status===409)await show(id);if(active)error.value=e.message}
  } finally {if(active)busy.value=false}
}
async function more() {
  busy.value=true;error.value=''
  try {
    const query=new URLSearchParams({sessionId:props.sessionId,turnId:props.turn.id,limit:'20'})
    if(cursor.value)query.set('cursor',cursor.value)
    const value=await request(`/feedback?${query}`)
    if(active){items.value=cursor.value?[...items.value,...value.items]:value.items;cursor.value=value.nextCursor}
  }catch(e){if(active)error.value=e.message}finally{if(active)busy.value=false}
}
onUnmounted(()=>{active=false;controllers.forEach(c=>c.abort())})
</script>

<template>
  <section class="feedback-panel" aria-label="本轮问题反馈">
    <button v-if="available.length&&!opened" class="quiet" @click="open">反馈本轮问题</button>
    <form v-if="opened&&draft" @submit.prevent="submit">
      <h3>反馈本轮问题</h3><p>记录你的疑问，原训练可以继续。反馈不会修改回答或重新生成诊断。</p>
      <label>问题类型<select v-model="draft.type" :disabled="busy||!!pending"><option v-for="type in Object.keys(draft.targets)" :key="type" :value="type">{{names[type]}}</option></select></label>
      <label>提交时的原始回答（可选中文字定位问题）<textarea :value="draft.transcript" readonly @select="selection" /></label>
      <p v-if="draft.span">已选择：“{{draft.span.quote}}” <button type="button" class="quiet" :disabled="busy||!!pending" @click="draft.span=null">清除选择</button></p>
      <label>问题说明<textarea v-model="draft.comment" maxlength="1000" :disabled="busy||!!pending" placeholder="哪一句判断有疑问，或哪道追问已经回答过？" /></label>
      <label>建议内容（可选）<textarea v-model="draft.suggestion" maxlength="1000" :disabled="busy||!!pending" placeholder="例如，你实际说的是哪个词。建议不会覆盖原文。" /></label>
      <label class="permission"><input type="checkbox" v-model="draft.allowEvaluation" :disabled="busy||!!pending">允许本条回答及关联录音用于离线效果验证，可随后撤回</label>
      <p v-if="pending">上次提交尚未确认，再次提交会核对同一份反馈。</p>
      <p v-if="conflict">草稿已保留。请先核对最新原文，再更新反馈对象。</p>
      <button v-if="conflict" type="button" :disabled="busy" @click="updateTarget">使用最新内容，保留说明</button>
      <button v-else class="primary" :disabled="busy||(!pending&&!draft.span&&!draft.comment.trim()&&!draft.suggestion.trim())">{{pending?'确认上次反馈':'提交反馈'}}</button>
      <button v-if="!pending" type="button" class="quiet" :disabled="busy" @click="opened=false">收起</button>
    </form>
    <p v-if="error" class="error" role="alert">{{error}}</p>
    <ul v-if="records.length"><li v-for="item in records" :key="item.id"><button class="quiet" :disabled="busy" @click="show(item.id)">{{names[item.type]}} · {{statusNames[item.status]||item.status}}</button></li></ul>
    <button v-if="(available.length||records.length)&&(!items||cursor)" class="quiet" :disabled="busy" @click="more">{{items?'更早的反馈':'查看本轮反馈记录'}}</button>
    <article v-if="detail" class="evidence">
      <div class="row"><h3>{{names[detail.type]}} · {{statusNames[detail.status]||detail.status}}</h3><button class="quiet" @click="detail=null">关闭详情</button></div>
      <p>以下内容保留自提交反馈时，后续训练不会改变这份记录。</p>
      <blockquote>{{detail.snapshot.turn.transcript}}</blockquote>
      <p v-if="detail.snapshot.turn.diagnosis">当时诊断：{{detail.snapshot.turn.diagnosis.feedback}}</p>
      <p v-if="detail.snapshot.actualNext">当时下一问：{{detail.snapshot.actualNext.prompt_text}}</p>
      <p v-if="detail.comment">你的说明：{{detail.comment}}</p><p v-if="detail.suggestion">你的建议：{{detail.suggestion}}</p>
      <p v-if="detail.conclusion">复核说明：{{detail.conclusion.message}}</p>
      <p>{{detail.allowEvaluation?'已允许用于离线效果验证':'未允许用于离线效果验证'}}</p>
      <button :disabled="busy" @click="permission">{{detail.allowEvaluation?'撤回后续评测许可':'允许用于离线效果验证'}}</button>
    </article>
  </section>
</template>

<style scoped>
.feedback-panel{border-top:1px solid #e1e8e4;margin-top:18px;padding-top:12px}
form,.evidence{background:#f7faf8;padding:18px;border-radius:12px;margin:12px 0}
label{display:block;margin:12px 0}textarea{width:100%;min-height:76px;box-sizing:border-box}
select{display:block;padding:8px;margin-top:6px}.permission{display:flex;align-items:flex-start;gap:8px}
.permission input{width:auto}blockquote{white-space:pre-wrap;margin:12px 0}ul{list-style:none;padding:0}
</style>
