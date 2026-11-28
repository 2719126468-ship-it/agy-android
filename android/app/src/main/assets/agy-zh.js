(function(){
  if (window.__agyZH) return; window.__agyZH = true;
  var D = {"Enter":"回车","Escape":"Esc","Cancel":"取消","Delete":"删除","General":"通用","Software":"软件","Customizations":"自定义","Provide Feedback":"提供反馈","Home":"首页","Copied":"已复制","Account":"账户","Aborted":"已中止","Shift":"Shift","Default":"默认","Browser":"浏览器","Open":"打开","Space":"空格","Meta":"Meta","Appearance":"外观","Canceled":"已取消","Files":"文件","Close":"关闭","Copy":"复制","Back":"返回","Control":"Ctrl","Refresh":"刷新","Code Search":"代码搜索","Backspace":"退格","Terminal":"终端","Disabled":"已禁用","Workspace":"工作区","Conversations":"对话","Working":"处理中","Unknown":"未知","Plugins":"插件","Thinking":"思考中","Dismiss":"忽略","Remote":"远程","Projects":"项目","Subagent":"子代理","Settings":"设置","Stop":"停止","Inherit Global":"继承全局","Commands":"命令","Running":"运行中","Agents":"代理","Loading...":"加载中…","Learn more":"了解更多","Project":"项目","Notifications":"通知","Deny":"拒绝","Environment":"环境","Try again":"重试","Artifact":"产物","New Conversation":"新对话","Pause":"暂停","Side Question":"追问","Retry":"重试","Submit":"提交","Save":"保存","Shortcuts":"快捷键","Enable":"启用","Review":"审查","Overview":"概览","Workspaces":"工作区","Models":"模型","Custom":"自定义","Done":"完成","Default Light":"默认浅色","Default Dark":"默认深色","Background Task Output":"后台任务输出","Conversation":"对话","Connect":"连接","Credentials":"凭据","Developer":"开发者","Jetski Chat":"Jetski 对话","Copy Path":"复制路径","New Workspace":"新工作区","Skip":"跳过","Search":"搜索","File":"文件","Blocked":"已阻止","Location":"位置","Zoom In":"放大","Zoom Out":"缩小","Monday":"星期一","Tuesday":"星期二","Wednesday":"星期三","Thursday":"星期四","Friday":"星期五","Saturday":"星期六","Sunday":"星期日","Clear":"清除","Blocking":"阻塞","Start":"开始","Accept":"接受","Decline":"拒绝","Approve":"批准","Reject":"驳回","Expand":"展开","Collapse":"收起","Show":"显示","Hide":"隐藏","Edit":"编辑","Rename":"重命名","Remove":"移除","Add":"添加","Create":"创建","Update":"更新","Apply":"应用","Reset":"重置","Confirm":"确认","Welcome":"欢迎"};
  var keys = Object.keys(D).sort(function(a,b){return b.length-a.length});
  var SKIP = {SCRIPT:1,STYLE:1,CODE:1,PRE:1,TEXTAREA:1,INPUT:1};
  function tr(t){
    var s = t.trim();
    if (!s) return null;
    if (D[s] !== undefined) return D[s];
    // 'Cancel (Esc)' 这类带后缀的
    for (var i=0;i<keys.length;i++){
      var k = keys[i];
      if (s.length > k.length + 3 && s.indexOf(k) === 0) {
        var rest = s.slice(k.length);
        if (/^[\s:.!?()\[\]·—–-]/.test(rest)) return D[k] + rest;
      }
    }
    return null;
  }
  function walkNode(n){
    if (n.nodeType === 3){
      var p = n.parentNode;
      if (!p || SKIP[p.nodeName]) return;
      if (p.isContentEditable) return;
      var r = tr(n.nodeValue);
      if (r !== null) n.nodeValue = r;
      return;
    }
    if (n.nodeType !== 1) return;
    if (SKIP[n.nodeName]) return;
    if (n.isContentEditable) return;
    var a = n.getAttribute && (n.getAttribute('placeholder') || n.getAttribute('title') || n.getAttribute('aria-label'));
    if (a){
      var ra = tr(a);
      if (ra !== null){
        if (n.getAttribute('placeholder')) n.setAttribute('placeholder', ra);
        if (n.getAttribute('title')) n.setAttribute('title', ra);
        if (n.getAttribute('aria-label')) n.setAttribute('aria-label', ra);
      }
    }
    for (var i=0;i<n.childNodes.length;i++) walkNode(n.childNodes[i]);
  }
  function run(){ try{ walkNode(document.body) }catch(e){} }
  var pending = null;
  function schedule(){ if (pending) return; pending = setTimeout(function(){ pending=null; run() }, 120) }
  document.addEventListener('DOMContentLoaded', function(){ run(); });
  window.addEventListener('load', function(){ run(); });
  try {
    new MutationObserver(schedule).observe(document.documentElement, {childList:true, subtree:true, characterData:true});
  } catch(e){}
  setTimeout(run, 1500); setTimeout(run, 4000); setTimeout(run, 9000);
})()