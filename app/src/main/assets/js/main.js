(function () {
  const scoreTxt = document.getElementById('scoreTxt');
  const bestTxt = document.getElementById('bestTxt');
  const coinTxt = document.getElementById('coinTxt');
  const speedTxt = document.getElementById('speedTxt');
  const centerMsg = document.getElementById('centerMsg');
  const msgTitle = document.getElementById('msgTitle');
  const msgDesc = document.getElementById('msgDesc');
  const msgBtn = document.getElementById('msgBtn');
  const cfgInfo = document.getElementById('cfgInfo');

  const world = new window.TempleWorld();
  const renderer = new window.TempleRenderer(document.getElementById('game'));
  bestTxt.textContent = world.best;

  function showMenu(isGameOver) {
    if (isGameOver) {
      msgTitle.textContent = 'OYUN BİTTİ';
      msgDesc.textContent =
        'Skor: ' + Math.floor(world.score) +
        '  |  Altın: ' + world.coins +
        '  |  En İyi: ' + world.best;
      msgBtn.textContent = 'TEKRAR BAŞLAMAK İÇİN OK TUŞUNA BAS VEYA EL SALLA';
    }
    centerMsg.classList.remove('hidden');
  }

  function startRun() {
    world.start();
    centerMsg.classList.add('hidden');
  }

  const camera = new window.CameraController({
    onPrefsChanged(label) {
      cfgInfo.textContent = label;
    },
    onMotion(m) {
      const now = performance.now();
      if (world.state === 'MENU') {
        if (m.jump || m.activePx > 125) startRun();
        return;
      }
      if (world.state === 'OVER') {
        if (now > world.overLockUntil && (m.jump || m.activePx > 140)) startRun();
        return;
      }
      world.setLane(m.lane);
      if (m.jump) world.jump();
      else if (m.slide) world.slide();
    }
  });
  cfgInfo.textContent = camera.getPrefsLabel();

  window.tvInput = function (dir) {
    if (world.state === 'MENU' || world.state === 'OVER') {
      if (dir === 'OK') {
        if (world.state === 'MENU' || performance.now() > world.overLockUntil) {
          startRun();
        }
      } else if (dir === 'LEFT') {
        camera.stepSensitivity(-1);
        window.AudioFX.click();
      } else if (dir === 'RIGHT') {
        camera.stepSensitivity(1);
        window.AudioFX.click();
      } else if (dir === 'UP' || dir === 'DOWN') {
        camera.toggleMirror();
        window.AudioFX.click();
      }
      return;
    }

    if (dir === 'LEFT') world.setLane(world.lane - 1);
    else if (dir === 'RIGHT') world.setLane(world.lane + 1);
    else if (dir === 'UP') world.jump();
    else if (dir === 'DOWN') world.slide();
  };

  window.addEventListener('keydown', (e) => {
    if (e.key === 'ArrowLeft') window.tvInput('LEFT');
    else if (e.key === 'ArrowRight') window.tvInput('RIGHT');
    else if (e.key === 'ArrowUp' || e.key === ' ') window.tvInput('UP');
    else if (e.key === 'ArrowDown') window.tvInput('DOWN');
    else if (e.key === 'Enter') window.tvInput('OK');
  });

  let lastTime = performance.now();
  let prevState = world.state;

  function frame(now) {
    const dt = Math.min(0.05, (now - lastTime) / 1000);
    lastTime = now;

    camera.tickWebFallback(now, world.lane);
    world.update(dt, now);

    if (prevState === 'PLAY' && world.state === 'OVER') {
      bestTxt.textContent = world.best;
      showMenu(true);
    }
    prevState = world.state;

    if (world.state === 'PLAY') {
      scoreTxt.textContent = Math.floor(world.score);
      coinTxt.textContent = world.coins;
      speedTxt.textContent = (world.speed / 25).toFixed(1) + 'x';
    }

    renderer.draw(world);
    requestAnimationFrame(frame);
  }

  requestAnimationFrame(frame);
})();
