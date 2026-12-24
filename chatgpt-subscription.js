(()=>{
  "use strict";
  const ID="xy-chatgpt-subscription";
  const native=window.AevrenSiwcNative;
  if(!native||typeof native.request!=="function")return; // The web edition cannot hold user OAuth tokens safely.
  const pending=new Map();
  let secret="",connected=false,email="",models=[],busy=false,note="",revocationNote="";
  const emit=()=>{if(document.querySelector("#xySiwcPanel"))render()};
  const request=(action,data={})=>new Promise((resolve,reject)=>{
    if(!secret){reject(new Error("原生登录尚未就绪"));return}
    const id="siwc_"+Date.now()+"_"+Math.random().toString(36).slice(2);
    const timeout=setTimeout(()=>{pending.delete(id);reject(new Error("请求超时"))},action==="login"?200000:120000);
    pending.set(id,{resolve,reject,timeout});
    try{native.request(id,secret,action,JSON.stringify(data))}
    catch(err){clearTimeout(timeout);pending.delete(id);reject(err)}
  });
  window.xySiwcNativeResolve=(id,raw)=>{
    const entry=pending.get(id);
    if(!entry)return;
    pending.delete(id);clearTimeout(entry.timeout);
    try{
      const result=JSON.parse(raw);
      if(result.error)entry.reject(new Error(String(result.error)));
      else entry.resolve(result);
    }catch(e){entry.reject(e)}
  };
  function ensureEndpoint(){
    if(!connected||!models.length)return;
    let ep=endpoints.find(x=>x.id===ID);
    if(!ep){
      ep={id:ID,name:"ChatGPT · 订阅",base:"https://api.openai.com/v1",
        key:"",protocol:"openai",model:models[0].id,models:models.map(x=>x.id),
        active:false,vision:false};
      endpoints.push(ep);
    }else{
      ep.name="ChatGPT · 订阅";
      ep.base="https://api.openai.com/v1";
      ep.protocol="openai";
      ep.key="";
      ep.models=models.map(x=>x.id);
      if(!ep.models.includes(ep.model))ep.model=ep.models[0];
    }
    save();
  }
  function removeEndpoint(){
    const index=endpoints.findIndex(x=>x.id===ID);
    if(index>=0)endpoints.splice(index,1);
    chats.forEach(c=>{if(c.xyApiChoice?.endpointId===ID)delete c.xyApiChoice});
    if(!endpoints.some(x=>x.active)&&endpoints[0])endpoints[0].active=true;
    save();
  }
  async function refreshModels(){
    const catalog=await request("models");
    models=Array.isArray(catalog.models)?catalog.models.filter(x=>x?.id):[];
    ensureEndpoint();
    if(!models.length)throw new Error("账号没有返回可用模型");
    return models;
  }
  async function updateStatus(){
    const status=await request("status");
    connected=!!status.connected&&!!status.planAuthorized;
    email=status.email||"";
    if(connected){
      try{await refreshModels();note=""}
      catch(e){note="读取模型失败："+e.message}
    }else {
      models=[];
      removeEndpoint();
    }
    emit();
  }
  window.xySiwcNativeReady=key=>{
    secret=String(key||"");
    updateStatus().catch(e=>{note="连接状态检查失败："+e.message;emit()});
  };
  const hub=window.xyApiHub;
  if(hub?.sendChat){
    const previous=hub.sendChat.bind(hub);
    hub.sendChat=async(ep,payload,stickyId)=>{
      if(ep?.id!==ID)return previous(ep,payload,stickyId);
      try{
        if(!connected)throw new Error("ChatGPT 尚未登录");
        const result=await request("chat",{model:payload.model,messages:payload.messages});
        return {routeId:ID,res:new Response(JSON.stringify({
          model:result.model,choices:[{message:{role:"assistant",content:result.reply},finish_reason:"stop"}]
        }),{status:200,headers:{"content-type":"application/json"}})};
      }catch(error){
        return {routeId:ID,res:new Response(JSON.stringify({error:{message:String(error?.message||error)}}),
          {status:502,headers:{"content-type":"application/json"}})};
      }
    };
  }
  function useModel(){
    const ep=endpoints.find(x=>x.id===ID);
    const picker=document.querySelector("#xySiwcModels");
    const model=picker?.value||ep?.model;
    if(!ep||!model)return;
    ep.model=model;
    const c=chat();if(c)c.xyApiChoice={endpointId:ID,model};
    save();
    note="当前对话已选择 "+model;
    render();
    window.xyApiHub?.selected?.();
  }
  const css=document.createElement("style");
  css.textContent=`#xySiwcPanel{margin:12px 0;padding:14px;border:1px solid var(--line,rgba(128,128,128,.25));border-radius:16px}
#xySiwcPanel h3{font-size:15px;margin:0 0 4px}
#xySiwcPanel p{font-size:12px;opacity:.8;margin:5px 0 11px}
#xySiwcPanel .xy-siwc-actions{display:flex;flex-wrap:wrap;gap:8px;margin-top:9px}
#xySiwcPanel button{font:inherit;border-radius:10px;padding:9px 12px;border:1px solid rgba(120,120,120,.35);background:transparent;color:inherit}
#xySiwcPanel button.primary{background:var(--accent,#426f57);color:white;border-color:transparent}
#xySiwcPanel select{width:100%;padding:9px;margin-top:8px;border-radius:10px;color:inherit;background:var(--panel,#fff);border:1px solid rgba(120,120,120,.35)}
#xySiwcPanel button:disabled{opacity:.5}
#xySiwcPanel small{display:block;line-height:1.55;overflow-wrap:anywhere;margin-top:8px}
`;
  document.head.append(css);

  function render(){
    const el=document.querySelector("#xySiwcPanel");
    if(!el)return;
    const status=el.querySelector("#xySiwcStatus");
    const modelBox=el.querySelector("#xySiwcModelBox");
    const btn=el.querySelector("#xySiwcLogin");
    const out=el.querySelector("#xySiwcNote");
    const signOut=el.querySelector("#xySiwcLogout");
    btn.disabled=busy||!secret;
    btn.textContent=busy?"正在连接…":connected?"重新授权 ChatGPT":"Continue with ChatGPT";
    status.textContent=connected?"已连接"+(email?" · "+email:""):"未连接";
    signOut.hidden=!connected;
    signOut.disabled=busy;
    modelBox.hidden=!connected;
    const picker=el.querySelector("#xySiwcModels");
    const selected=window.xyApiHub?.selected?.();
    const selectedModel=selected?.endpoint?.id===ID?selected.model:endpoints.find(x=>x.id===ID)?.model;
    picker.replaceChildren(...models.map(m=>{
      const option=document.createElement("option");
      option.value=m.id;option.textContent=m.name||m.id;
      if(m.id===selectedModel)option.selected=true;
      return option;
    }));
    el.querySelector("#xySiwcUse").disabled=busy||!models.length;
    el.querySelector("#xySiwcReload").disabled=busy||!connected;
    out.textContent=note||revocationNote;
  }
  function mount(){
    const list=document.querySelector("#endpointList");
    if(!list||document.querySelector("#xySiwcPanel"))return;
    const section=document.createElement("section");
    section.id="xySiwcPanel";
    section.innerHTML=`<h3>ChatGPT 订阅</h3>
      <p>通过 OpenAI 官方授权，在 Android 砚屿中使用已获授权的 ChatGPT 订阅额度，不需要 API Key。不会自动同步 ChatGPT 的聊天记录。</p>
      <small id="xySiwcStatus" role="status">检查中</small>
      <div class="xy-siwc-actions">
        <button id="xySiwcLogin" class="primary" type="button">Continue with ChatGPT</button>
        <button id="xySiwcLogout" type="button" hidden>退出登录</button>
      </div>
      <div id="xySiwcModelBox" hidden>
        <select id="xySiwcModels" aria-label="选择 ChatGPT 模型"></select>
        <div class="xy-siwc-actions">
          <button id="xySiwcUse" class="primary" type="button">当前对话使用此模型</button>
          <button id="xySiwcReload" type="button">刷新模型列表</button>
        </div>
      </div>
      <small id="xySiwcNote" role="status" aria-live="polite"></small>
      <small>登录在系统浏览器完成，凭据仅存于 Android 加密存储。当前连接提供文字聊天；其他 API、角色、记忆和 MCP 保持原样。限额与可用模型以 OpenAI 实际授权为准。</small>`;
    list.insertAdjacentElement("beforebegin",section);
    section.querySelector("#xySiwcLogin").addEventListener("click",async()=>{
      if(busy)return;
      busy=true;note="正在打开系统浏览器进行授权…";render();
      try{
        const status=await request("login");
        connected=!!status.connected&&!!status.planAuthorized;
        email=status.email||"";
        note="授权成功，正在读取可用模型…";render();
        await refreshModels();
        note="登录成功，请选择当前对话使用的模型";
      }catch(e){note="登录未完成："+e.message}
      finally{busy=false;render()}
    });
    section.querySelector("#xySiwcLogout").addEventListener("click",async()=>{
      if(busy)return;
      busy=true;render();
      try{
        const result=await request("logout");
        connected=false;email="";models=[];removeEndpoint();
        note=result.revocationConfirmed?"已退出 ChatGPT":"本机已退出；远程撤销未确认，请在 ChatGPT 设置中检查授权";
      }catch(e){note="退出失败："+e.message}
      finally{busy=false;render()}
    });
    section.querySelector("#xySiwcUse").addEventListener("click",useModel);
    section.querySelector("#xySiwcReload").addEventListener("click",async()=>{
      if(busy)return;busy=true;render();
      try{await refreshModels();note="模型列表已更新"}
      catch(e){note="刷新失败："+e.message}
      finally{busy=false;render()}
    });
    render();
  }
  const oldOpen=openPanel;
  openPanel=function(type){
    const result=oldOpen(type);
    if(type==="settings")requestAnimationFrame(mount);
    return result;
  };
})();