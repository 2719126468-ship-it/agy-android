(function(){
  // agy 的「自定义 / 市场」页依赖内部域名 http://jetski/，
  // 它的 marketplace 默认值是 "google3"（Google 内网代号）。
  // 在手机上这个域名根本解析不了，页面会一直转圈最后报
  //   Failed to load marketplace bundles. Please try again.
  // 这是上游产品限制，本地没法让它真的连上。
  //
  // 这里做两件事：
  //   1. 把该页的失败提示换成能看懂的中文说明
  //   2. 避免无限重试把 UI 卡住
  if (window.__agyJetski) return; window.__agyJetski = true;

  var NOTE = '此页面依赖 Google 内部服务（jetski / google3），在手机上无法访问。' +
             '技能、插件、MCP、规则这些项目在本地仍然是可用的，只是市场检索拉不到内容。';

  var FAIL_PAT = /Failed to load (marketplace|bundles|customization|featured)|无法加载|加载失败/i;

  function annotate(){
    var nodes = document.querySelectorAll('div,span,p,section');
    for (var i = 0; i < nodes.length; i++) {
      var n = nodes[i];
      if (n.childElementCount !== 0) continue;
      var t = (n.textContent || '').trim();
      if (!t || t.length > 160) continue;
      if (!FAIL_PAT.test(t)) continue;
      if (n.getAttribute('data-agy-note')) continue;
      n.setAttribute('data-agy-note', '1');
      n.textContent = '市场数据不可用';
      var p = document.createElement('div');
      p.setAttribute('data-agy-note', '1');
      p.style.cssText = 'margin-top:10px;font-size:12px;line-height:1.6;opacity:.72;max-width:32em';
      p.textContent = NOTE;
      n.parentNode && n.parentNode.insertBefore(p, n.nextSibling);
    }
  }

  var timer = null;
  function schedule(){ if (timer) return; timer = setTimeout(function(){ timer = null; annotate() }, 400) }
  try { new MutationObserver(schedule).observe(document.documentElement, {childList:true, subtree:true, characterData:true}) } catch(e){}
  setTimeout(annotate, 2000);
  setTimeout(annotate, 6000);
})();
