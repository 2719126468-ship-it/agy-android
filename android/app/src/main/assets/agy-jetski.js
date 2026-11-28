(function(){
  // ── 为什么这个文件存在 ──────────────────────────────────────────────
  // agy 的「自定义 / 市场」页要连内部服务，公网环境必然失败。三条独立证据：
  //
  // 1) 前端构造的链接是 http://jetski/customizations/marketplaces/<mk>/...
  //    （main.js 里 I6c / lod 两个函数，marketplace 默认值写死 "google3"）
  //    这个链接只用于「复制」，真正的数据请求走 LS。
  //
  // 2) LS 二进制里有
  //      /google/src/files/head/depot/google3/learning/agents/jetski/lin
  //    这是 Google 内部 CitC 工作区的路径，LS 启动时会 stat 它：
  //      LinPluginMigration: depot path ... is not accessible
  //    也就是说 "google3" 在 LS 眼里是一个**内部代码库**，不是域名。
  //
  // 3) LS 的公开后端只有 aicode.googleapis.com（generateContent /
  //    queryConfiguration / selfAssignLicense / sendTelemetry），
  //    没有 marketplace 接口。所以市场数据只能来自内网。
  //
  // 还有一条实测：给 LS 设 HTTP_PROXY/HTTPS_PROXY 后，代理端一条请求都收不到
  // —— 它不遵循代理环境变量。所以没法靠代理把它绕过去。
  //
  // 结论：市场/自定义页在手机上无法真正可用。这里做两件事：
  //   a) 把加载失败的提示换成能看懂的中文说明，别让人以为是自己网络坏了
  //   b) 明确写出「本地已有的技能/规则/MCP 仍然可用」，避免误以为全部失效
  if (window.__agyJetski) return; window.__agyJetski = true;

  var NOTE =
    '这一页的数据来自 Google 内部服务（marketplace 默认值是 google3，' +
    'LS 会去找内部代码库路径 /google/src/files/head/depot/google3/...），' +
    '公网无法访问，因此列表永远是空的。\n' +
    '本地已有的技能、规则、MCP、代理配置不受影响，仍然正常生效——' +
    '只有「从市场浏览/安装」这一步用不了。';

  // 这些是页面上真实会出现的失败文案
  var FAIL_PAT = /Failed to load|marketplace.*(bundles|catalog|featured)|No bundles available|Unable to load/i;

  function annotate(){
    var nodes = document.querySelectorAll('div,span,p,section,h3,h4');
    for (var i = 0; i < nodes.length; i++) {
      var n = nodes[i];
      if (n.childElementCount !== 0) continue;
      var t = (n.textContent || '').trim();
      if (!t || t.length > 200) continue;
      if (!FAIL_PAT.test(t)) continue;
      if (n.getAttribute('data-agy-jetski')) continue;
      n.setAttribute('data-agy-jetski', '1');
      n.textContent = '市场数据不可用';
      var box = document.createElement('div');
      box.setAttribute('data-agy-jetski', '1');
      box.style.cssText =
        'margin-top:12px;font-size:12.5px;line-height:1.7;opacity:.75;' +
        'max-width:34em;white-space:pre-wrap';
      box.textContent = NOTE;
      if (n.parentNode) n.parentNode.insertBefore(box, n.nextSibling);
    }
  }

  var timer = null;
  function schedule(){ if (timer) return; timer = setTimeout(function(){ timer = null; annotate() }, 350) }

  if (document.readyState !== 'loading') annotate();
  document.addEventListener('DOMContentLoaded', annotate);
  window.addEventListener('load', annotate);
  try {
    new MutationObserver(schedule).observe(document.documentElement,
      {childList: true, subtree: true, characterData: true});
  } catch(e) {}
  setTimeout(annotate, 2500);
  setTimeout(annotate, 7000);
  window.__agyJetskiApply = annotate;
})();
