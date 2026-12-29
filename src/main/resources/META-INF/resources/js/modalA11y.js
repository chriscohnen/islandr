const FOCUSABLE = 'a[href],button:not([disabled]),input:not([disabled]),select:not([disabled]),textarea:not([disabled]),[tabindex]:not([tabindex="-1"])';

export function trapFocus(container) {
  const els = container.querySelectorAll(FOCUSABLE);
  if (!els.length) return;
  const first = els[0];
  const last = els[els.length - 1];
  function handler(e) {
    if (e.key !== "Tab") return;
    if (e.shiftKey) {
      if (document.activeElement === first) { e.preventDefault(); last.focus(); }
    } else {
      if (document.activeElement === last) { e.preventDefault(); first.focus(); }
    }
  }
  container.addEventListener("keydown", handler);
  return () => container.removeEventListener("keydown", handler);
}

export function useModalA11y(vue, modalRefName) {
  let cleanup = null;
  let previousFocus = null;
  return {
    onOpen() {
      previousFocus = document.activeElement;
      vue.$nextTick(() => {
        const el = vue.$refs[modalRefName];
        if (!el) return;
        cleanup = trapFocus(el);
        const first = el.querySelector(FOCUSABLE);
        if (first) first.focus();
      });
    },
    onClose() {
      if (cleanup) { cleanup(); cleanup = null; }
      if (previousFocus && previousFocus.focus) {
        previousFocus.focus();
        previousFocus = null;
      }
    },
  };
}
