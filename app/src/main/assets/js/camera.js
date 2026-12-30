(function () {
  const SENS_PRESETS = [
    { name: 'DÜŞÜK',  mult: 2.5,  floor: 19, minCluster: 15, jumpPx: 13, slidePx: 15 },
    { name: 'ORTA',   mult: 1.9,  floor: 13, minCluster: 10, jumpPx: 9,  slidePx: 11 },
    { name: 'YÜKSEK', mult: 1.45, floor: 9,  minCluster: 7,  jumpPx: 7,  slidePx: 8  },
    { name: 'ULTRA',  mult: 1.15, floor: 6,  minCluster: 5,  jumpPx: 5,  slidePx: 6  }
  ];

  class CameraController {
    constructor(callbacks) {
      this.cb = callbacks;
      this.sensIdx = Number(localStorage.getItem('mt_sens') || 1);
      if (this.sensIdx < 0 || this.sensIdx >= SENS_PRESETS.length) this.sensIdx = 1;
      this.mirror = localStorage.getItem('mt_mirror') !== '0';

      this.camBox = document.getElementById('camBox');
      this.camVideo = document.getElementById('camVideo');
      this.camOverlay = document.getElementById('camOverlay');
      this.octx = this.camOverlay.getContext('2d');
      this.camStatus = document.getElementById('camStatus');
      this.actionBadge = document.getElementById('actionBadge');
      this.badgeUntil = 0;

      this.mode = window.AndroidBridge ? 'NATIVE' : 'WEB';
      this.webStarted = false;

      // Web fallback buffers
      this.W = 48;
      this.H = 36;
      this.workCanvas = document.createElement('canvas');
      this.workCanvas.width = this.W;
      this.workCanvas.height = this.H;
      this.wctx = this.workCanvas.getContext('2d', { willReadFrequently: true });
      this.gray = new Uint8Array(this.W * this.H);
      this.prevGray = new Uint8Array(this.W * this.H);
      this.diffBuf = new Uint8Array(this.W * this.H);
      this.colWeight = new Uint16Array(this.W);
      this.hasPrev = false;
      this.camReady = false;
      this.lastVideoTime = -1;
      this.lastProcess = 0;
      this.camFrames = 0;
      this.fpsClock = performance.now();
      this.smoothX = 0.5;
      this.baseY = 0.52;
      this.anchorX = 0.5;
      this.hasAnchor = false;
      this.lastStepTime = 0;
      this.lastJumpTime = 0;
      this.lastSlideTime = 0;
      this.activeTrack = { x: 0.5, y: 0.5, active: false };

      this.syncPrefs();

      // Bind native callbacks
      window.onNativeMotion = (lane, x, y, jump, slide, activePx, fps) => {
        this.cb.onMotion({ lane, x, y, jump, slide, activePx, fps });
      };

      window.enableWebCameraFallback = (reason) => {
        this.mode = 'WEB';
        this.startWebCamera(reason);
      };

      // If opened in a regular desktop browser, start Web camera immediately
      if (this.mode === 'WEB') {
        this.startWebCamera('Tarayıcı Modu');
      }
    }

    getPrefsLabel() {
      return 'HASSASİYET (Sol/Sağ): ' + SENS_PRESETS[this.sensIdx].name +
        '  |  AYNA (Yukarı/Aşağı): ' + (this.mirror ? 'AÇIK' : 'KAPALI');
    }

    stepSensitivity(delta) {
      this.sensIdx = (this.sensIdx + delta + SENS_PRESETS.length) % SENS_PRESETS.length;
      this.syncPrefs();
    }

    toggleMirror() {
      this.mirror = !this.mirror;
      this.syncPrefs();
    }

    syncPrefs() {
      localStorage.setItem('mt_sens', String(this.sensIdx));
      localStorage.setItem('mt_mirror', this.mirror ? '1' : '0');
      this.camVideo.style.transform = this.mirror ? 'scaleX(-1)' : 'scaleX(1)';
      if (window.AndroidBridge && window.AndroidBridge.setCameraConfig) {
        try { window.AndroidBridge.setCameraConfig(this.sensIdx, this.mirror); } catch (e) {}
      }
      if (this.cb.onPrefsChanged) this.cb.onPrefsChanged(this.getPrefsLabel());
    }

    showWebBadge(text, bg) {
      this.actionBadge.textContent = text;
      this.actionBadge.style.background = bg;
      this.actionBadge.style.display = 'block';
      this.badgeUntil = performance.now() + 450;
    }

    async startWebCamera(reason) {
      if (this.webStarted) return;
      this.webStarted = true;
      this.camBox.classList.remove('hidden');

      if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
        this.camStatus.textContent = 'KAMERA API YOK (' + (reason || '') + ')';
        this.camStatus.className = 'err';
        return;
      }

      const tries = [
        { video: { width: { ideal: 320 }, height: { ideal: 240 }, frameRate: { ideal: 30, min: 15 } }, audio: false },
        { video: { width: { ideal: 320 }, height: { ideal: 240 } }, audio: false },
        { video: true, audio: false }
      ];
      let lastErr = '';
      for (const c of tries) {
        try {
          const stream = await navigator.mediaDevices.getUserMedia(c);
          this.camVideo.srcObject = stream;
          await this.camVideo.play();
          this.camReady = true;
          this.camStatus.textContent = 'WEB KAMERA AKTİF';
          this.camStatus.className = '';
          return;
        } catch (err) {
          lastErr = err && err.name ? err.name : String(err);
        }
      }
      this.camStatus.textContent = 'KAMERA BULUNAMADI (' + lastErr + ')';
      this.camStatus.className = 'err';
    }

    tickWebFallback(now, currentLane) {
      if (this.badgeUntil && now > this.badgeUntil) {
        this.actionBadge.style.display = 'none';
        this.badgeUntil = 0;
      }
      if (this.mode !== 'WEB' || !this.camReady || this.camVideo.readyState < 2) return;

      const vt = this.camVideo.currentTime;
      if (vt === this.lastVideoTime && (now - this.lastProcess) < 40) return;
      this.lastVideoTime = vt;
      this.lastProcess = now;

      this.camFrames++;
      if (now - this.fpsClock >= 1000) {
        const fps = Math.round((this.camFrames * 1000) / (now - this.fpsClock));
        this.camFrames = 0;
        this.fpsClock = now;
        const warn = fps < 12 ? ' (IŞIĞI AÇ!)' : '';
        this.camStatus.textContent = fps + ' FPS | WEB | ' + SENS_PRESETS[this.sensIdx].name + warn;
        this.camStatus.className = fps < 12 ? 'warn' : '';
      }

      const W = this.W, H = this.H;
      this.wctx.save();
      if (this.mirror) {
        this.wctx.scale(-1, 1);
        this.wctx.drawImage(this.camVideo, -W, 0, W, H);
      } else {
        this.wctx.drawImage(this.camVideo, 0, 0, W, H);
      }
      this.wctx.restore();

      const data = this.wctx.getImageData(0, 0, W, H).data;
      let totalDiff = 0;
      const len = W * H;

      for (let i = 0, p = 0; i < len; i++, p += 4) {
        const g = (data[p] * 3 + data[p + 1] * 6 + data[p + 2]) / 10;
        this.gray[i] = g;
        if (this.hasPrev) {
          const d = g > this.prevGray[i] ? (g - this.prevGray[i]) : (this.prevGray[i] - g);
          this.diffBuf[i] = d;
          totalDiff += d;
        }
        this.prevGray[i] = g;
      }
      if (!this.hasPrev) {
        this.hasPrev = true;
        return;
      }

      const sens = SENS_PRESETS[this.sensIdx];
      const thresh = Math.max(sens.floor, (totalDiff / len) * sens.mult + 5);

      const octx = this.octx;
      octx.clearRect(0, 0, 272, 170);
      const sx = 272 / W;
      const sy = 170 / H;

      octx.fillStyle = 'rgba(56,189,248,0.16)';
      octx.fillRect(currentLane * (272 / 3), 0, 272 / 3, 170);

      octx.strokeStyle = 'rgba(56,189,248,0.55)';
      octx.lineWidth = 1.5;
      octx.beginPath();
      octx.moveTo(272 / 3, 0); octx.lineTo(272 / 3, 170);
      octx.moveTo(272 * 2 / 3, 0); octx.lineTo(272 * 2 / 3, 170);
      octx.stroke();

      octx.strokeStyle = 'rgba(250,204,21,0.45)';
      octx.setLineDash([4, 4]);
      octx.beginPath();
      octx.moveTo(0, 10 * sy); octx.lineTo(272, 10 * sy);
      octx.moveTo(0, 26 * sy); octx.lineTo(272, 26 * sy);
      octx.stroke();
      octx.setLineDash([]);

      this.colWeight.fill(0);
      let totalActive = 0;
      octx.fillStyle = 'rgba(34,197,94,0.72)';

      for (let y = 0; y < H; y++) {
        const off = y * W;
        for (let x = 0; x < W; x++) {
          if (this.diffBuf[off + x] > thresh) {
            this.colWeight[x]++;
            totalActive++;
            octx.fillRect(x * sx, y * sy, sx, sy);
          }
        }
      }

      let bestCol = Math.floor(W / 2);
      let bestWin = 0;
      for (let c = 4; c < W - 4; c++) {
        let sum = 0;
        for (let k = c - 4; k <= c + 4; k++) sum += this.colWeight[k];
        if (sum > bestWin) { bestWin = sum; bestCol = c; }
      }

      let lane = currentLane;
      let jump = false;
      let slide = false;

      if (bestWin >= sens.minCluster) {
        const xMin = Math.max(0, bestCol - 6);
        const xMax = Math.min(W - 1, bestCol + 6);
        let sumX = 0, sumY = 0, bandCount = 0, topCount = 0, botCount = 0;
        for (let y = 0; y < H; y++) {
          const off = y * W;
          for (let x = xMin; x <= xMax; x++) {
            if (this.diffBuf[off + x] > thresh) {
              sumX += x; sumY += y; bandCount++;
              if (y < 10) topCount++;
              if (y >= 26) botCount++;
            }
          }
        }
        if (bandCount >= sens.minCluster) {
          const nx = (sumX / bandCount) / W;
          const ny = (sumY / bandCount) / H;
          this.smoothX = this.smoothX * 0.22 + nx * 0.78;
          this.activeTrack = { x: this.smoothX, y: ny, active: true };

          if (!this.hasAnchor) {
            this.anchorX = this.smoothX;
            this.hasAnchor = true;
          }

          const stepDelta = this.smoothX - this.anchorX;
          const stepThreshold = this.sensIdx === 3 ? 0.085 : (this.sensIdx === 2 ? 0.105 : 0.13);

          if ((now - this.lastStepTime) > 380) {
            if (stepDelta > stepThreshold && lane < 2) {
              lane++;
              this.anchorX = this.smoothX;
              this.lastStepTime = now;
            } else if (stepDelta < -stepThreshold && lane > 0) {
              lane--;
              this.anchorX = this.smoothX;
              this.lastStepTime = now;
            } else {
              this.anchorX = this.anchorX * 0.94 + this.smoothX * 0.06;
            }
          }

          const isJump = (topCount >= sens.jumpPx) || (ny < this.baseY - 0.14);
          const isSlide = ((botCount >= sens.slidePx) && topCount < 4) || (ny > this.baseY + 0.15);

          if (isJump && (now - this.lastJumpTime) > 420) {
            this.lastJumpTime = now;
            jump = true;
            this.showWebBadge('ZIPLA!', 'rgba(14,165,233,0.92)');
          } else if (isSlide && (now - this.lastSlideTime) > 420) {
            this.lastSlideTime = now;
            slide = true;
            this.showWebBadge('EĞİL!', 'rgba(217,119,6,0.92)');
          } else {
            this.baseY = this.baseY * 0.96 + ny * 0.04;
          }

          this.cb.onMotion({ lane, x: this.smoothX, y: ny, jump, slide, activePx: totalActive, fps: 0 });
        }
      } else {
        this.activeTrack.active = false;
      }

      if (this.activeTrack.active) {
        octx.fillStyle = '#facc15';
        octx.beginPath();
        octx.arc(this.activeTrack.x * 272, this.activeTrack.y * 170, 7, 0, Math.PI * 2);
        octx.fill();
        octx.strokeStyle = '#000';
        octx.lineWidth = 2;
        octx.stroke();
      }
    }
  }

  window.CameraController = CameraController;
})();
