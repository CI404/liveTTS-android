/* Android host adapter: the shared renderer has no bundled character. */
(function () {
  'use strict';
  var v = window.vits;
  var loading = document.getElementById('loading');
  if (!v || !window.__probe || !window.__probe.app) {
    loading.textContent = '渲染资源不可用，请导入角色卡或检查安装包';
    return;
  }
  var reload = v.reloadModel;
  v.reloadModel = function (url, hint) {
    window.LIVE2D_MODEL_URL = url;
    loading.classList.remove('hidden');
    return reload(url, hint || window.LIVE2D_VIEW_HINT);
  };
  if (!window.LIVE2D_MODEL_URL && !window.LIVE2D_MODEL_URL_OVERRIDE) {
    loading.textContent = '还没有角色卡 · 请在设置中导入';
    console.info('Live2D: normal empty state; host bridge ready');
    if (window.vitsHost) window.vitsHost.onReady();
  }
})();
