(function () {
  const BASE_SPEED = 25;
  const MAX_SPEED = 54;

  class TempleWorld {
    constructor() {
      this.state = 'MENU'; // MENU | PLAY | OVER
      this.best = Number(localStorage.getItem('mt_best') || 0);
      this.overLockUntil = 0;
      this.reset();
    }

    reset() {
      this.score = 0;
      this.coins = 0;
      this.speed = BASE_SPEED;
      this.dist = 0;
      this.runTime = 0;
      this.lane = 1;
      this.playerX = 0;
      this.playerY = 0;
      this.velY = 0;
      this.slideTimer = 0;
      this.obstacles = [];
      this.pickups = [];
      this.popups = [];
      this.spawnTimer = 0.7;
    }

    start() {
      this.reset();
      this.state = 'PLAY';
      window.AudioFX.start();
    }

    gameOver(now) {
      this.state = 'OVER';
      this.overLockUntil = now + 1350;
      if (this.score > this.best) {
        this.best = Math.floor(this.score);
        localStorage.setItem('mt_best', String(this.best));
      }
      window.AudioFX.crash();
    }

    setLane(newLane) {
      const clamped = Math.max(0, Math.min(2, newLane));
      if (clamped !== this.lane) {
        this.lane = clamped;
        if (window.AndroidBridge && window.AndroidBridge.setGameLane) {
          try { window.AndroidBridge.setGameLane(this.lane); } catch (e) {}
        }
      }
    }

    jump() {
      if (this.state !== 'PLAY') return;
      if (this.playerY <= 0.03) {
        this.velY = 15.6;
        this.slideTimer = 0;
        window.AudioFX.jump();
      }
    }

    slide() {
      if (this.state !== 'PLAY') return;
      this.slideTimer = 0.65;
      if (this.playerY > 0) this.velY = -22;
      window.AudioFX.slide();
    }

    spawnWave() {
      const obsLane = Math.floor(Math.random() * 3);
      const types = ['PILLAR', 'LOW', 'HIGH'];
      const type = types[Math.floor(Math.random() * types.length)];
      this.obstacles.push({ lane: obsLane, z: 78, type });

      // Occasionally add a second pillar in another lane at higher speeds
      if (this.speed > 34 && Math.random() < 0.32) {
        const secondLane = (obsLane + 1 + Math.floor(Math.random() * 2)) % 3;
        this.obstacles.push({ lane: secondLane, z: 78, type: Math.random() < 0.5 ? 'LOW' : 'HIGH' });
      }

      const coinLane = (obsLane + 1 + Math.floor(Math.random() * 2)) % 3;
      for (let k = 0; k < 4; k++) {
        this.pickups.push({ lane: coinLane, z: 70 + k * 4.2, taken: false });
      }
    }

    update(dt, now) {
      if (this.state !== 'PLAY') {
        this.runTime += dt;
        return;
      }

      this.runTime += dt;
      this.speed = Math.min(MAX_SPEED, this.speed + dt * 0.48);
      this.dist += this.speed * dt;
      this.score += this.speed * dt * 0.62;

      const targetX = (this.lane - 1) * 2.4;
      this.playerX += (targetX - this.playerX) * Math.min(1, dt * 24);

      if (this.playerY > 0 || this.velY > 0) {
        this.playerY += this.velY * dt;
        this.velY -= 39 * dt;
        if (this.playerY < 0) {
          this.playerY = 0;
          this.velY = 0;
        }
      }
      if (this.slideTimer > 0) {
        this.slideTimer = Math.max(0, this.slideTimer - dt);
      }

      this.spawnTimer -= dt;
      if (this.spawnTimer <= 0) {
        this.spawnWave();
        this.spawnTimer = Math.max(0.62, 1.38 - (this.speed - BASE_SPEED) * 0.02);
      }

      // Obstacles
      for (let i = this.obstacles.length - 1; i >= 0; i--) {
        const o = this.obstacles[i];
        o.z -= this.speed * dt;
        if (o.z < 4.55 && o.z > 2.45) {
          const ox = (o.lane - 1) * 2.4;
          if (Math.abs(this.playerX - ox) < 0.96) {
            const hitLow = o.type === 'LOW' && this.playerY < 1.05;
            const hitHigh = o.type === 'HIGH' && this.slideTimer <= 0;
            const hitPillar = o.type === 'PILLAR';
            if (hitLow || hitHigh || hitPillar) {
              this.gameOver(now);
              return;
            }
          }
        }
        if (o.z < 0.5) this.obstacles.splice(i, 1);
      }

      // Coins
      for (let i = this.pickups.length - 1; i >= 0; i--) {
        const c = this.pickups[i];
        c.z -= this.speed * dt;
        if (!c.taken && c.z < 4.8 && c.z > 2.2) {
          const cx = (c.lane - 1) * 2.4;
          if (Math.abs(this.playerX - cx) < 1.25) {
            c.taken = true;
            this.coins++;
            this.score += 25;
            this.popups.push({ text: '+25', x: this.playerX, y: this.playerY + 2.2, life: 0.65 });
            window.AudioFX.coin();
          }
        }
        if (c.z < 0.5 || c.taken) this.pickups.splice(i, 1);
      }

      // Floating score popups
      for (let i = this.popups.length - 1; i >= 0; i--) {
        const p = this.popups[i];
        p.y += dt * 1.9;
        p.life -= dt;
        if (p.life <= 0) this.popups.splice(i, 1);
      }
    }
  }

  window.TempleWorld = TempleWorld;
})();
