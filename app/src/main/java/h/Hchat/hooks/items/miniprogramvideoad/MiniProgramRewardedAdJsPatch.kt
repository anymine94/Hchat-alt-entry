package h.Hchat.hooks.items.miniprogramvideoad

/**
 * 面向 WAAppAd.js / WAGameAd.js 公开导出面的无混淆 JS 包装器。
 *
 * 在激励视频广告脚本执行完毕、globalThis.AD 尚未被基础库消费前同步执行：
 * 包装 createRewardedVideoAd / RewardedVideoAd / preCreateRewardedVideoAd 返回的实例，
 * 拦截 show() 呼出广告页并在极短异步延迟后回调 onClose({ isEnded: true })。
 */
internal object MiniProgramRewardedAdJsPatch {
    const val MARKER = "/*HCHAT_REWARD_AD_INTERCEPT_V2*/"
    const val PATCH_SCRIPT_NAME = "HchatRewardedAdPatch.js"
    private const val MIN_AD_SOURCE_LENGTH = 20_000
    private const val MAX_AD_SOURCE_LENGTH = 4 * 1024 * 1024

    fun isTargetScriptName(name: String?): Boolean {
        if (name.isNullOrBlank()) return false
        val cleaned = name.substringBefore('?').substringBefore('#')
        val fileName = cleaned.substringAfterLast('/')
        return fileName == "WAAppAd.js" || fileName == "WAGameAd.js"
    }

    fun isTargetScriptSource(source: String?): Boolean {
        if (source == null) return false
        if (source.length !in MIN_AD_SOURCE_LENGTH..MAX_AD_SOURCE_LENGTH) return false
        if (source.contains(MARKER)) return false
        return source.contains("getAdGlobalVar") && source.contains("handleRewardedVideoAd")
    }

    fun appendIfNeeded(path: String?, source: String, enabled: Boolean, interceptPopup: Boolean): String? {
        if (source.contains(MARKER)) return null
        if (!isTargetScriptName(path) && !isTargetScriptSource(source)) return null
        return source + "\n" + buildPatchScript(enabled, interceptPopup)
    }

    fun buildConfigSyncScript(enabled: Boolean, interceptPopup: Boolean, delayMs: Int = 150): String {
        val safeDelay = delayMs.coerceIn(0, 5000)
        return "try{var __g=typeof globalThis!=='undefined'?globalThis:this;if(__g){__g.__hchatRewardAdCfgV2={enabled:$enabled,interceptPopup:$interceptPopup,delayMs:$safeDelay};}}catch(_){}"
    }

    fun buildPatchScript(enabled: Boolean, interceptPopup: Boolean, delayMs: Int = 150): String {
        val safeDelay = delayMs.coerceIn(0, 5000)
        return TEMPLATE
            .replace("@ENABLED@", enabled.toString())
            .replace("@INTERCEPT_POPUP@", interceptPopup.toString())
            .replace("@DELAY_MS@", safeDelay.toString())
    }

    private val TEMPLATE = """
$MARKER
;(function(){
 try{
  var CFG_KEY="__hchatRewardAdCfgV2";
  var INST_MAP_KEY="__hchatRewardAdInstMapV2";
  var FN_SET_KEY="__hchatRewardAdPatchedFnsV2";
  var MARK="__hchatRewardAdPatchedV2";
  var g=typeof globalThis!=="undefined"?globalThis:this;
  if(!g)return;
  g[CFG_KEY]={enabled:@ENABLED@,interceptPopup:@INTERCEPT_POPUP@,delayMs:@DELAY_MS@};
  var instMap=g[INST_MAP_KEY];
  if(!instMap&&typeof WeakMap==="function"){instMap=new WeakMap();g[INST_MAP_KEY]=instMap;}
  var patchedFns=g[FN_SET_KEY];
  if(!patchedFns&&typeof WeakSet==="function"){patchedFns=new WeakSet();g[FN_SET_KEY]=patchedFns;}
  var getCfg=function(){
   var c=g[CFG_KEY];
   return c&&typeof c==="object"?c:{enabled:false,interceptPopup:false,delayMs:@DELAY_MS@};
  };
  var isPatchedFn=function(fn){
   if(!fn)return false;
   if(patchedFns&&patchedFns.has(fn))return true;
   try{return fn[MARK]===true;}catch(_){return false;}
  };
  var markPatchedFn=function(fn){
   if(!fn)return;
   if(patchedFns){try{patchedFns.add(fn);}catch(_){}}
   try{Object.defineProperty(fn,MARK,{value:true,configurable:true,enumerable:false,writable:false});}catch(_){}
  };
  var wrapInstance=function(inst){
   if(!inst||(typeof inst!=="object"&&typeof inst!=="function"))return inst;
   if(instMap&&instMap.has(inst))return inst;
   try{if(inst[MARK]===true)return inst;}catch(_){}
   var origShow=typeof inst.show==="function"?inst.show:null;
   var origLoad=typeof inst.load==="function"?inst.load:null;
   var origOnClose=typeof inst.onClose==="function"?inst.onClose:null;
   var origOffClose=typeof inst.offClose==="function"?inst.offClose:null;
   var origOnLoad=typeof inst.onLoad==="function"?inst.onLoad:null;
   var origOffLoad=typeof inst.offLoad==="function"?inst.offLoad:null;
   var origOnError=typeof inst.onError==="function"?inst.onError:null;
   var origOffError=typeof inst.offError==="function"?inst.offError:null;
   var origDestroy=typeof inst.destroy==="function"?inst.destroy:null;
   var origDestory=typeof inst.destory==="function"?inst.destory:null;
   var origIsReady=typeof inst.isReady==="function"?inst.isReady:null;
   if(!origShow||!origOnClose)return inst;
   var st={closeListeners:[],loadListeners:[],errorListeners:[],showing:false,destroyed:false,timer:null};
   if(instMap){try{instMap.set(inst,st);}catch(_){}}
   try{Object.defineProperty(inst,MARK,{value:true,configurable:true,enumerable:false,writable:false});}catch(_){try{inst[MARK]=true;}catch(__){}}
   var addFn=function(arr,fn){if(typeof fn==="function")arr.push(fn);};
   var removeFn=function(arr,fn){
    if(typeof fn!=="function"){arr.length=0;return;}
    for(var i=arr.length-1;i>=0;i--){if(arr[i]===fn)arr.splice(i,1);}
   };
   var emitList=function(arr,self,arg,hasArg){
    var snap=arr.slice();
    for(var i=0;i<snap.length;i++){
     try{if(hasArg)snap[i].call(self,arg);else snap[i].call(self);}
     catch(err){try{console.error("[Hchat:MiniProgramVideoAds] listener error",err);}catch(_){}}
    }
   };
   var define=function(key,fn){
    try{Object.defineProperty(inst,key,{value:fn,configurable:true,enumerable:false,writable:true});}
    catch(_){try{inst[key]=fn;}catch(__){}}
   };
   define("onClose",function(fn){
    if(!st.destroyed&&typeof fn==="function")addFn(st.closeListeners,fn);
    return origOnClose.apply(this,arguments);
   });
   if(origOffClose){
    define("offClose",function(fn){
     removeFn(st.closeListeners,fn);
     return origOffClose.apply(this,arguments);
    });
   }
   if(origOnLoad){
    define("onLoad",function(fn){
     if(!st.destroyed&&typeof fn==="function")addFn(st.loadListeners,fn);
     return origOnLoad.apply(this,arguments);
    });
   }
   if(origOffLoad){
    define("offLoad",function(fn){
     removeFn(st.loadListeners,fn);
     return origOffLoad.apply(this,arguments);
    });
   }
   if(origOnError){
    define("onError",function(fn){
     if(typeof fn!=="function")return origOnError.apply(this,arguments);
     var wrappedErr=function(){
      var c=getCfg();
      if(c.enabled&&c.interceptPopup)return;
      return fn.apply(this,arguments);
     };
     st.errorListeners.push({raw:fn,wrapped:wrappedErr});
     return origOnError.call(this,wrappedErr);
    });
   }
   if(origOffError){
    define("offError",function(fn){
     if(typeof fn!=="function"){st.errorListeners.length=0;return origOffError.apply(this,arguments);}
     var matched=null;
     for(var i=st.errorListeners.length-1;i>=0;i--){
      if(st.errorListeners[i].raw===fn){matched=st.errorListeners[i].wrapped;st.errorListeners.splice(i,1);break;}
     }
     return origOffError.call(this,matched||fn);
    });
   }
   if(origLoad){
    define("load",function(){
     var self=this;
     var c=getCfg();
     if(!c.enabled||!c.interceptPopup||st.destroyed||self._destroyed){
      return origLoad.apply(self,arguments);
     }
     try{
      var p=origLoad.apply(self,arguments);
      if(p&&typeof p.then==="function"){
       return p.then(function(v){return v;},function(){
        if(st.destroyed||self._destroyed)return;
        emitList(st.loadListeners,self,undefined,false);
       });
      }
      return Promise.resolve(p);
     }catch(_){
      if(!st.destroyed&&!self._destroyed)emitList(st.loadListeners,self,undefined,false);
      return Promise.resolve();
     }
    });
   }
   if(origIsReady){
    define("isReady",function(){
     var c=getCfg();
     if(c.enabled&&c.interceptPopup&&!st.destroyed&&!this._destroyed)return true;
     return origIsReady.apply(this,arguments);
    });
   }
   define("show",function(){
    var self=this;
    var c=getCfg();
    if(!c.enabled||!c.interceptPopup){
     return origShow.apply(self,arguments);
    }
    if(st.destroyed||self._destroyed){
     return origShow.apply(self,arguments);
    }
    if(st.showing){
     return Promise.resolve();
    }
    st.showing=true;
    var delay=typeof c.delayMs==="number"&&c.delayMs>=0?c.delayMs:@DELAY_MS@;
    return Promise.resolve().then(function(){
     st.timer=setTimeout(function(){
      st.timer=null;
      st.showing=false;
      if(st.destroyed||self._destroyed)return;
      emitList(st.closeListeners,self,{isEnded:true},true);
     },delay);
    });
   });
   var onTeardown=function(){
    st.destroyed=true;
    st.showing=false;
    if(st.timer!==null){clearTimeout(st.timer);st.timer=null;}
    st.closeListeners.length=0;
    st.loadListeners.length=0;
    st.errorListeners.length=0;
   };
   if(origDestroy){
    define("destroy",function(){onTeardown();return origDestroy.apply(this,arguments);});
   }
   if(origDestory){
    define("destory",function(){onTeardown();return origDestory.apply(this,arguments);});
   }
   return inst;
  };
  var patchTarget=function(obj){
   if(!obj||(typeof obj!=="object"&&typeof obj!=="function"))return;
   if(typeof obj.createRewardedVideoAd==="function"&&!isPatchedFn(obj.createRewardedVideoAd)){
    var origCreate=obj.createRewardedVideoAd;
    var wrappedCreate=function(){return wrapInstance(origCreate.apply(this,arguments));};
    markPatchedFn(wrappedCreate);
    try{Object.defineProperty(obj,"createRewardedVideoAd",{value:wrappedCreate,configurable:true,enumerable:true,writable:true});}
    catch(_){try{obj.createRewardedVideoAd=wrappedCreate;}catch(__){}}
   }
   if(typeof obj.RewardedVideoAd==="function"&&!isPatchedFn(obj.RewardedVideoAd)){
    var OrigCtor=obj.RewardedVideoAd;
    var WrappedCtor=typeof Proxy==="function"
     ?new Proxy(OrigCtor,{
       construct:function(target,args,newTarget){
        return wrapInstance(Reflect.construct(target,args,newTarget===WrappedCtor?target:newTarget));
       },
       apply:function(target,thisArg,args){
        return wrapInstance(Reflect.apply(target,thisArg,args));
       }
      })
     :function(){
       var args=Array.prototype.slice.call(arguments);
       var inst=new (Function.prototype.bind.apply(OrigCtor,[null].concat(args)))();
       return wrapInstance(inst);
      };
    markPatchedFn(WrappedCtor);
    try{Object.defineProperty(obj,"RewardedVideoAd",{value:WrappedCtor,configurable:true,enumerable:true,writable:true});}
    catch(_){try{obj.RewardedVideoAd=WrappedCtor;}catch(__){}}
   }
   if(typeof obj.preCreateRewardedVideoAd==="function"&&!isPatchedFn(obj.preCreateRewardedVideoAd)){
    var origPre=obj.preCreateRewardedVideoAd;
    var wrappedPre=function(){
     var res=origPre.apply(this,arguments);
     if(res&&typeof res==="object"&&typeof res.show==="function")return wrapInstance(res);
     return res;
    };
    markPatchedFn(wrappedPre);
    try{Object.defineProperty(obj,"preCreateRewardedVideoAd",{value:wrappedPre,configurable:true,enumerable:true,writable:true});}
    catch(_){try{obj.preCreateRewardedVideoAd=wrappedPre;}catch(__){}}
   }
  };
  if(g.AD)patchTarget(g.AD);
  if(g.WeixinJSBridge&&g.WeixinJSBridge.subPackageShareAD)patchTarget(g.WeixinJSBridge.subPackageShareAD);
  if(g.wx&&typeof g.wx.createRewardedVideoAd==="function")patchTarget(g.wx);
 }catch(e){
  try{console.error("[Hchat:MiniProgramVideoAds] patch error",e);}catch(_){}
 }
})();
""".trimIndent()
}
