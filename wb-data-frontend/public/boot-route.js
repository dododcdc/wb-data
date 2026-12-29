(function () {
  var path = window.location.pathname.replace(/\/+$/, '') || '/';
  var route = 'default';
  if (path === '/') route = 'dashboard';
  else if (path.indexOf('/query') === 0) route = 'query';
  document.documentElement.setAttribute('data-boot-route', route);
})();
