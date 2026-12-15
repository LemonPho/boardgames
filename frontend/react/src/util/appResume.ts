// Fires when the app likely lost its connections while away: the page became visible again,
// was restored from the back/forward cache, or the network came back. Debounced so one wake
// (which can fire several of these at once) triggers one callback.
const RESUME_DEBOUNCE_MS = 300;

export function onAppResume(fn: () => void): () => void {
  let timer: ReturnType<typeof setTimeout> | null = null;

  const trigger = () => {
    if (timer !== null) clearTimeout(timer);
    timer = setTimeout(() => {
      timer = null;
      fn();
    }, RESUME_DEBOUNCE_MS);
  };

  const onVisibilityChange = () => {
    if (document.visibilityState === "visible") trigger();
  };
  // Only a bfcache restore counts; a normal page load mounts everything fresh anyway.
  const onPageShow = (event: PageTransitionEvent) => {
    if (event.persisted) trigger();
  };

  document.addEventListener("visibilitychange", onVisibilityChange);
  window.addEventListener("pageshow", onPageShow);
  window.addEventListener("online", trigger);

  return () => {
    document.removeEventListener("visibilitychange", onVisibilityChange);
    window.removeEventListener("pageshow", onPageShow);
    window.removeEventListener("online", trigger);
    if (timer !== null) clearTimeout(timer);
    timer = null;
  };
}
