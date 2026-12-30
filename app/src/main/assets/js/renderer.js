(function () {
  class TempleRenderer {
    constructor(canvas) {
      this.canvas = canvas;
      this.ctx = canvas.getContext('2d');
      this.resize();
      window.addEventListener('resize', () => this.resize());
    }

    resize() {
      this.canvas.width = window.innerWidth;
      this.canvas.height = window.innerHeight;
    }

    project(wx, wy, wz) {
      const fov = this.canvas.height * 0.92;
      const z = Math.max(0.5, wz);
      const scale = fov / z;
      const sx = this.canvas.width * 0.5 + wx * scale;
      const sy = this.canvas.height * 0.44 - (wy - 2.6) * scale;
      return { x: sx, y: sy, s: scale };
    }

    draw(world) {
      const ctx = this.ctx;
      const w = this.canvas.width;
      const h = this.canvas.height;

      // 1. Sunset Temple Sky
      const sky = ctx.createLinearGradient(0, 0, 0, h * 0.52);
      sky.addColorStop(0, '#070d1f');
      sky.addColorStop(0.55, '#1e293b');
      sky.addColorStop(1, '#9a3412');
      ctx.fillStyle = sky;
      ctx.fillRect(0, 0, w, h * 0.48);

      // Sun glow at horizon
      const sunX = w * 0.5;
      const sunY = h * 0.41;
      const sunR = Math.min(w, h) * 0.12;
      const sunGrad = ctx.createRadialGradient(sunX, sunY, sunR * 0.15, sunX, sunY, sunR * 1.9);
      sunGrad.addColorStop(0, 'rgba(254, 240, 138, 0.95)');
      sunGrad.addColorStop(0.45, 'rgba(251, 146, 60, 0.45)');
      sunGrad.addColorStop(1, 'rgba(251, 146, 60, 0)');
      ctx.fillStyle = sunGrad;
      ctx.beginPath();
      ctx.arc(sunX, sunY, sunR * 1.9, 0, Math.PI * 2);
      ctx.fill();

      // 2. Ground
      ctx.fillStyle = '#181513';
      ctx.fillRect(0, h * 0.44, w, h * 0.56);

      // 3. Stone Causeway
      const farL = this.project(-3.9, 0, 82);
      const farR = this.project(3.9, 0, 82);
      const nearL = this.project(-3.9, 0, 2);
      const nearR = this.project(3.9, 0, 2);

      ctx.fillStyle = '#292524';
      ctx.beginPath();
      ctx.moveTo(farL.x, farL.y);
      ctx.lineTo(farR.x, farR.y);
      ctx.lineTo(nearR.x, nearR.y);
      ctx.lineTo(nearL.x, nearL.y);
      ctx.closePath();
      ctx.fill();

      // Active lane subtle glow strip
      const laneLeftX = (world.lane - 1) * 2.4 - 1.2;
      const laneRightX = (world.lane - 1) * 2.4 + 1.2;
      const afL = this.project(laneLeftX, 0, 82);
      const afR = this.project(laneRightX, 0, 82);
      const anL = this.project(laneLeftX, 0, 2);
      const anR = this.project(laneRightX, 0, 2);
      ctx.fillStyle = 'rgba(56, 189, 248, 0.11)';
      ctx.beginPath();
      ctx.moveTo(afL.x, afL.y);
      ctx.lineTo(afR.x, afR.y);
      ctx.lineTo(anR.x, anR.y);
      ctx.lineTo(anL.x, anL.y);
      ctx.closePath();
      ctx.fill();

      // Horizontal stone tile lines & flickering torch pillars
      const offset = world.dist % 6;
      const flicker = 0.88 + Math.sin(world.runTime * 16) * 0.12;
      for (let z = 78 - offset; z >= 2; z -= 6) {
        const pL = this.project(-3.9, 0, z);
        const pR = this.project(3.9, 0, z);
        ctx.strokeStyle = 'rgba(251, 191, 36, 0.22)';
        ctx.lineWidth = Math.max(1, pL.s * 0.04);
        ctx.beginPath();
        ctx.moveTo(pL.x, pL.y);
        ctx.lineTo(pR.x, pR.y);
        ctx.stroke();

        for (const side of [-4.6, 4.6]) {
          const baseP = this.project(side, 0, z);
          const topP = this.project(side, 5.2, z);
          const pw = baseP.s * 0.68;
          ctx.fillStyle = '#44403c';
          ctx.fillRect(baseP.x - pw / 2, topP.y, pw, baseP.y - topP.y);
          ctx.fillStyle = '#57534e';
          ctx.fillRect(baseP.x - pw * 0.62, topP.y, pw * 1.24, Math.max(2, pw * 0.22));

          // Torch flame
          const fr = pw * 0.36 * flicker;
          ctx.fillStyle = '#f97316';
          ctx.beginPath();
          ctx.arc(topP.x, topP.y - fr * 0.4, fr, 0, Math.PI * 2);
          ctx.fill();
          ctx.fillStyle = '#fde047';
          ctx.beginPath();
          ctx.arc(topP.x, topP.y - fr * 0.4, fr * 0.52, 0, Math.PI * 2);
          ctx.fill();
        }
      }

      // Lane divider rails
      for (const lx of [-1.2, 1.2]) {
        const f = this.project(lx, 0, 82);
        const n = this.project(lx, 0, 2);
        ctx.strokeStyle = 'rgba(56, 189, 248, 0.55)';
        ctx.lineWidth = 3;
        ctx.beginPath();
        ctx.moveTo(f.x, f.y);
        ctx.lineTo(n.x, n.y);
        ctx.stroke();
      }

      // 4. Depth-sorted Coins & Obstacles
      const drawables = [];
      for (const o of world.obstacles) drawables.push({ kind: 'obs', z: o.z, obj: o });
      for (const c of world.pickups) drawables.push({ kind: 'coin', z: c.z, obj: c });
      drawables.sort((a, b) => b.z - a.z);

      const spin = Math.abs(Math.cos(world.runTime * 6));
      for (const item of drawables) {
        if (item.kind === 'coin') {
          const c = item.obj;
          const cx = (c.lane - 1) * 2.4;
          const bob = Math.sin(world.runTime * 5 + c.z) * 0.12;
          const p = this.project(cx, 1.15 + bob, c.z);
          const r = Math.max(3, p.s * 0.36);
          const rx = Math.max(2, r * (0.35 + 0.65 * spin));
          ctx.fillStyle = '#facc15';
          ctx.beginPath();
          ctx.ellipse(p.x, p.y, rx, r, 0, 0, Math.PI * 2);
          ctx.fill();
          ctx.strokeStyle = '#fef08a';
          ctx.lineWidth = Math.max(1, r * 0.18);
          ctx.stroke();
        } else {
          const o = item.obj;
          const ox = (o.lane - 1) * 2.4;
          const pB = this.project(ox, 0, o.z);
          const bw = pB.s * 1.78;
          if (o.type === 'LOW') {
            const pT = this.project(ox, 1.2, o.z);
            ctx.fillStyle = '#ef4444';
            ctx.fillRect(pB.x - bw / 2, pT.y, bw, pB.y - pT.y);
            ctx.fillStyle = '#fef08a';
            ctx.fillRect(pB.x - bw / 2, pT.y, bw, Math.max(3, (pB.y - pT.y) * 0.24));
          } else if (o.type === 'HIGH') {
            const pMid = this.project(ox, 1.5, o.z);
            const pTop = this.project(ox, 3.2, o.z);
            ctx.fillStyle = '#f59e0b';
            ctx.fillRect(pB.x - bw / 2, pTop.y, bw, pMid.y - pTop.y);
            ctx.fillStyle = '#78350f';
            ctx.fillRect(pB.x - bw / 2, pMid.y, bw * 0.15, pB.y - pMid.y);
            ctx.fillRect(pB.x + bw / 2 - bw * 0.15, pMid.y, bw * 0.15, pB.y - pMid.y);
          } else {
            const pTop = this.project(ox, 3.4, o.z);
            ctx.fillStyle = '#dc2626';
            ctx.fillRect(pB.x - bw / 2, pTop.y, bw, pB.y - pTop.y);
            ctx.strokeStyle = '#fca5a5';
            ctx.lineWidth = Math.max(1, pB.s * 0.06);
            ctx.strokeRect(pB.x - bw / 2, pTop.y, bw, pB.y - pTop.y);
          }
        }
      }

      // 5. Animated Player Character
      const pZ = 3.6;
      const shadow = this.project(world.playerX, 0, pZ);
      const shadowScale = Math.max(0.45, 1 - world.playerY * 0.18);
      ctx.fillStyle = 'rgba(0, 0, 0, 0.52)';
      ctx.beginPath();
      ctx.ellipse(shadow.x, shadow.y, shadow.s * 0.58 * shadowScale, shadow.s * 0.18 * shadowScale, 0, 0, Math.PI * 2);
      ctx.fill();

      const sliding = world.slideTimer > 0;
      const bodyH = sliding ? 0.95 : 1.98;
      const pFoot = this.project(world.playerX, world.playerY, pZ);
      const pHead = this.project(world.playerX, world.playerY + bodyH, pZ);
      const pw = pFoot.s * 0.86;
      const stride = world.state === 'PLAY' && world.playerY <= 0.05 && !sliding ? Math.sin(world.runTime * 15) * pw * 0.18 : 0;

      // Legs
      if (!sliding) {
        ctx.fillStyle = '#1d4ed8';
        const legTop = pFoot.y - (pFoot.y - pHead.y) * 0.38;
        ctx.fillRect(pFoot.x - pw * 0.34, legTop + stride * 0.3, pw * 0.28, pFoot.y - legTop - stride * 0.3);
        ctx.fillRect(pFoot.x + pw * 0.06, legTop - stride * 0.3, pw * 0.28, pFoot.y - legTop + stride * 0.3);
      }

      // Torso
      const torsoTop = pHead.y + pw * 0.38;
      const torsoBot = sliding ? pFoot.y : pFoot.y - (pFoot.y - pHead.y) * 0.35;
      ctx.fillStyle = sliding ? '#38bdf8' : '#22c55e';
      ctx.fillRect(pFoot.x - pw * 0.48, torsoTop, pw * 0.96, torsoBot - torsoTop);

      // Head
      ctx.fillStyle = '#fde047';
      ctx.beginPath();
      ctx.arc(pHead.x, pHead.y + pw * 0.22, pw * 0.32, 0, Math.PI * 2);
      ctx.fill();

      // 6. Floating "+25" Coin Popups
      ctx.font = 'bold 26px sans-serif';
      ctx.textAlign = 'center';
      for (const pop of world.popups) {
        const pp = this.project(pop.x, pop.y, pZ);
        ctx.fillStyle = 'rgba(250, 204, 21, ' + Math.max(0, pop.life * 1.5).toFixed(2) + ')';
        ctx.fillText(pop.text, pp.x, pp.y);
      }

      // 7. Subtle Speed Lines at high speed
      if (world.state === 'PLAY' && world.speed > 34) {
        const alpha = Math.min(0.28, (world.speed - 34) / 60);
        ctx.strokeStyle = 'rgba(186, 230, 253, ' + alpha.toFixed(2) + ')';
        ctx.lineWidth = 2;
        for (let k = 0; k < 8; k++) {
          const ang = (k / 8) * Math.PI * 2 + world.runTime * 0.8;
          const r1 = Math.min(w, h) * 0.36;
          const r2 = Math.max(w, h) * 0.65;
          ctx.beginPath();
          ctx.moveTo(w * 0.5 + Math.cos(ang) * r1, h * 0.45 + Math.sin(ang) * r1);
          ctx.lineTo(w * 0.5 + Math.cos(ang) * r2, h * 0.45 + Math.sin(ang) * r2);
          ctx.stroke();
        }
      }
    }
  }

  window.TempleRenderer = TempleRenderer;
})();
