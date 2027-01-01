// GoatCounter analytics (https://wisdom.softinio.com), shared with
// www.softinio.com and watch.softinio.com. Each path is prefixed with the
// hostname so the sites' pages stay apart in the one GoatCounter site.
// goatherd.js, our replacement for GoatCounter's count.js, also sends events
// for time on page, scroll depth, and outbound and download clicks. It is
// injected from here rather than listed as a second script, so these settings
// are always in place before it runs. It never counts localhost, so the local
// preview server is not counted.
(function () {
  window.goatcounter = {
    path: function (p) { return location.host + p; }
  };

  var script = document.createElement('script');
  script.async = true;
  script.src = 'https://wisdom.softinio.com/goatherd.js';
  script.setAttribute('data-goatcounter', 'https://wisdom.softinio.com/count');
  document.head.appendChild(script);
})();
