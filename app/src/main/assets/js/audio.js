(function () {
  let ctx = null;

  function ensureCtx() {
    if (!ctx) {
      const AC = window.AudioContext || window.webkitAudioContext;
      if (AC) ctx = new AC();
    }
    if (ctx && ctx.state === 'suspended') {
      ctx.resume().catch(() => {});
    }
    return ctx;
  }

  function tone(freq, dur, type = 'sine', vol = 0.08, slideTo = null) {
    try {
      const ac = ensureCtx();
      if (!ac) return;
      const osc = ac.createOscillator();
      const gain = ac.createGain();
      osc.type = type;
      osc.frequency.setValueAtTime(freq, ac.currentTime);
      if (slideTo) {
        osc.frequency.exponentialRampToValueAtTime(slideTo, ac.currentTime + dur);
      }
      gain.gain.setValueAtTime(vol, ac.currentTime);
      gain.gain.exponentialRampToValueAtTime(0.0001, ac.currentTime + dur);
      osc.connect(gain);
      gain.connect(ac.destination);
      osc.start();
      osc.stop(ac.currentTime + dur);
    } catch (e) {}
  }

  window.AudioFX = {
    start() { tone(440, 0.16, 'triangle', 0.10, 660); },
    jump()  { tone(340, 0.13, 'sine',     0.09, 580); },
    slide() { tone(260, 0.11, 'triangle', 0.08, 140); },
    coin()  { tone(880, 0.09, 'sine',     0.08, 1320); },
    crash() { tone(180, 0.36, 'sawtooth', 0.13, 65); },
    click() { tone(420, 0.05, 'sine',     0.06); }
  };
})();
