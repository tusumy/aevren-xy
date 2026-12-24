const test=require("node:test");
const assert=require("node:assert/strict");
const vm=require("node:vm");
const fs=require("node:fs");
const path=require("node:path");

test("Android SIWC provider authenticates via native bridge and never exports OAuth tokens to the page", async()=>{
  const source=fs.readFileSync(path.join(__dirname,"../chatgpt-subscription.js"),"utf8");
  const endpoints=[{id:"old",name:"旧 API",model:"old",base:"https://example.test/v1",active:true}];
  const chats=[{id:1,messages:[]}];
  let saves=0;
  const requested=[];
  const hub={sendChat:async()=>{throw Error("regular API must not be used")},selected:()=>null};
  const root={
    window:{
      xyApiHub:hub,
      AevrenSiwcNative:{
        request(id,secret,action,raw){
          requested.push({action,secret,body:JSON.parse(raw)});
          const value=action==="status"
            ?{connected:true,planAuthorized:true,email:"test@example.com"}
            :action==="models"
            ?{models:[{id:"gpt-test",name:"Test GPT"}]}
            :action==="chat"
            ?{reply:"测试回复",model:"gpt-test"}
            :{error:"unexpected action"};
          root.window.xySiwcNativeResolve(id,JSON.stringify(value));
        }
      }
    },
    document:{
      head:{append(){}},
      createElement(tag){assert.equal(tag,"style");return {textContent:""}},
      querySelector(){return null}
    },
    endpoints,chats,
    chat:()=>chats[0],
    save:()=>saves++,
    openPanel:()=>{},
    requestAnimationFrame:fn=>fn(),
    setTimeout,clearTimeout,
    Response,
    Math,Date,JSON,Error,
  };
  vm.runInNewContext(source,root,{filename:"chatgpt-subscription.js"});
  root.window.xySiwcNativeReady("capability");
  for(let i=0;i<20;i++)await Promise.resolve();
  const ep=endpoints.find(x=>x.id==="xy-chatgpt-subscription");
  assert.ok(ep);
  assert.equal(ep.model,"gpt-test");
  assert.equal(ep.key,"");
  assert.ok(saves>0);
  const result=await hub.sendChat(ep,{model:"gpt-test",messages:[{role:"user",content:"你好"}]});
  assert.equal(result.res.status,200);
  assert.equal((await result.res.json()).choices[0].message.content,"测试回复");
  assert.deepEqual(requested.map(x=>x.action),["status","models","chat"]);
  assert.equal(requested[2].body.messages[0].content,"你好");
  assert.ok(!Object.keys(ep).some(x=>/token|secret/i.test(x)));
});
