(function () {
  function copyText(text, btn) {
    var markDone = function () {
      btn.classList.add("is-done");
      btn.setAttribute("aria-label", "已复制");
      var label = btn.querySelector(".copy-text");
      if (label) label.textContent = "已复制";
      window.setTimeout(function () {
        btn.classList.remove("is-done");
        btn.setAttribute("aria-label", "复制命令");
        if (label) label.textContent = "复制";
      }, 2000);
    };

    var fallback = function () {
      var area = document.createElement("textarea");
      area.value = text;
      area.setAttribute("readonly", "");
      area.style.position = "fixed";
      area.style.left = "-9999px";
      document.body.appendChild(area);
      area.select();
      document.execCommand("copy");
      area.remove();
      markDone();
    };

    if (navigator.clipboard && navigator.clipboard.writeText) {
      navigator.clipboard.writeText(text).then(markDone).catch(fallback);
    } else {
      fallback();
    }
  }

  document.querySelectorAll("[data-copy-target]").forEach(function (btn) {
    btn.addEventListener("click", function () {
      var targetId = btn.getAttribute("data-copy-target");
      var target = targetId ? document.getElementById(targetId) : null;
      if (!target) return;
      var text = target.innerText.replace(/\n+$/, "");
      copyText(text, btn);
    });
  });

  var toggle = document.querySelector(".nav-toggle");
  var nav = document.querySelector("#site-nav");
  if (toggle && nav) {
    toggle.addEventListener("click", function () {
      var open = nav.classList.toggle("is-open");
      toggle.setAttribute("aria-expanded", open ? "true" : "false");
    });
    nav.querySelectorAll("a").forEach(function (link) {
      link.addEventListener("click", function () {
        if (nav.classList.contains("is-open")) {
          nav.classList.remove("is-open");
          toggle.setAttribute("aria-expanded", "false");
        }
      });
    });
  }

  function bindTabGroup(groupSelector, panelAttr) {
    var group = document.querySelector(groupSelector);
    if (!group) return;
    var tabs = Array.prototype.slice.call(group.querySelectorAll('[role="tab"]'));
    if (!tabs.length) return;

    function activate(tab, focusTab) {
      var targetKey = tab.getAttribute("data-tab");
      tabs.forEach(function (item) {
        var active = item === tab;
        item.classList.toggle("is-active", active);
        item.setAttribute("aria-selected", active ? "true" : "false");
        item.setAttribute("tabindex", active ? "0" : "-1");
      });
      document.querySelectorAll("[" + panelAttr + "]").forEach(function (panel) {
        var match = panel.getAttribute(panelAttr) === targetKey;
        if (match) panel.removeAttribute("hidden");
        else panel.setAttribute("hidden", "");
      });
      if (focusTab) tab.focus();
    }

    tabs.forEach(function (tab, idx) {
      tab.addEventListener("click", function () {
        activate(tab, false);
      });
      tab.addEventListener("keydown", function (event) {
        var nextIdx = -1;
        if (event.key === "ArrowRight") nextIdx = (idx + 1) % tabs.length;
        else if (event.key === "ArrowLeft") nextIdx = (idx - 1 + tabs.length) % tabs.length;
        else if (event.key === "Home") nextIdx = 0;
        else if (event.key === "End") nextIdx = tabs.length - 1;
        if (nextIdx >= 0) {
          event.preventDefault();
          activate(tabs[nextIdx], true);
        }
      });
    });
  }

  bindTabGroup("#bench-tabs", "data-bench-panel");
  bindTabGroup("#qs-tabs", "data-qs-panel");

  var pluginFilters = document.querySelectorAll("[data-plugin-filter]");
  var pluginCards = document.querySelectorAll("[data-plugin-cat]");
  if (pluginFilters.length && pluginCards.length) {
    pluginFilters.forEach(function (btn) {
      btn.addEventListener("click", function () {
        var cat = btn.getAttribute("data-plugin-filter");
        pluginFilters.forEach(function (item) {
          var active = item === btn;
          item.classList.toggle("is-active", active);
          item.setAttribute("aria-pressed", active ? "true" : "false");
        });
        pluginCards.forEach(function (card) {
          var show = cat === "all" || card.getAttribute("data-plugin-cat") === cat;
          if (show) card.removeAttribute("hidden");
          else card.setAttribute("hidden", "");
        });
      });
    });
  }

  var roverToggle = document.querySelector("#rover-toggle");
  var roverTip = document.querySelector("#rover-tip");
  var roverBot = document.querySelector("#rover-bot");
  if (roverToggle && roverTip && roverBot) {
    var drag = { on: false, moved: false, x: 0, y: 0, left: 0, top: 0 };

    roverToggle.addEventListener("pointerdown", function (event) {
      if (event.button !== 0) return;
      drag.on = true;
      drag.moved = false;
      drag.x = event.clientX;
      drag.y = event.clientY;
      var rect = roverBot.getBoundingClientRect();
      drag.left = rect.left;
      drag.top = rect.top;
      roverToggle.setPointerCapture(event.pointerId);
    });

    roverToggle.addEventListener("pointermove", function (event) {
      if (!drag.on) return;
      var dx = event.clientX - drag.x;
      var dy = event.clientY - drag.y;
      if (Math.abs(dx) > 4 || Math.abs(dy) > 4) drag.moved = true;
      if (!drag.moved) return;
      roverBot.classList.add("is-drag");
      var width = roverBot.offsetWidth;
      var height = roverBot.offsetHeight;
      var left = Math.min(window.innerWidth - width - 8, Math.max(8, drag.left + dx));
      var top = Math.min(window.innerHeight - height - 8, Math.max(8, drag.top + dy));
      roverBot.style.left = left + "px";
      roverBot.style.top = top + "px";
      roverBot.style.right = "auto";
      roverBot.style.bottom = "auto";
    });

    function endDrag() {
      drag.on = false;
      roverBot.classList.remove("is-drag");
    }

    roverToggle.addEventListener("pointerup", endDrag);
    roverToggle.addEventListener("pointercancel", endDrag);

    roverToggle.addEventListener("click", function () {
      if (drag.moved) {
        drag.moved = false;
        return;
      }
      var open = roverTip.hasAttribute("hidden");
      if (open) roverTip.removeAttribute("hidden");
      else roverTip.setAttribute("hidden", "");
      roverToggle.setAttribute("aria-expanded", open ? "true" : "false");
      roverBot.classList.remove("is-hit");
      void roverBot.offsetWidth;
      roverBot.classList.add("is-hit");
    });
  }

  var nodes = document.querySelectorAll(".reveal");
  var reduce = window.matchMedia("(prefers-reduced-motion: reduce)").matches;
  if (reduce || !("IntersectionObserver" in window)) {
    nodes.forEach(function (el) { el.classList.add("is-in"); });
    return;
  }

  var observer = new IntersectionObserver(function (entries) {
    entries.forEach(function (entry) {
      if (!entry.isIntersecting) return;
      entry.target.classList.add("is-in");
      observer.unobserve(entry.target);
    });
  }, { threshold: 0.08 });

  nodes.forEach(function (el) { observer.observe(el); });
})();
