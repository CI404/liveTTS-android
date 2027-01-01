/* PMX additive motion. One controller per loaded skeleton. Angles below are degrees.
 * The host restores the base before the next animation sample, never integrating bone transforms. */
(function (root) {
  'use strict';
  const RAD = Math.PI / 180;
  const clamp = (x, lo, hi) => Math.max(lo, Math.min(hi, x));
  const follow = (from, to, dt, tau) => from + (to - from) * -Math.expm1(-dt / tau);
  const smooth = x => x * x * (3 - 2 * x);
  const aliases = {
    head: ['頭', 'head', '头'], neck: ['首', 'neck', '脖子'],
    chest: ['上半身2', '上半身２', 'upperbody2', 'chest', '上半身', 'upperbody'],
    eyes: ['両目', 'eyes', '双眼'], leftEye: ['左目', 'eye.l', 'lefteye'],
    rightEye: ['右目', 'eye.r', 'righteye'],
    left: ['左肩', 'shoulder.l', 'leftshoulder'], right: ['右肩', 'shoulder.r', 'rightshoulder'],
    armL: ['左腕', 'arm.l', 'leftarm'], armR: ['右腕', 'arm.r', 'rightarm']
  };
  const idleOptions = {
    breathing: { hz: 0.235, inhaleFraction: 0.41, shoulderLiftDeg: 0.95 },
    sway: { driftWeight: 0.44, driftHz: 0.063, chestRollDeg: 0.58 },
    arm: { swingDeg: 2.2, elbowBreathDeg: 0.52 },
    headTarget: { minIntervalSec: 5, maxIntervalSec: 10, yawDeg: 2.4, pitchDeg: 1.6 },
    blink: { minPeriodSec: 2.7, maxPeriodSec: 5.8, doubleChance: 0.12 },
    actions: { minIntervalSec: 16, maxIntervalSec: 33 }
  };
  function key(s) { return String(s || '').toLowerCase().replace(/[ _-]/g, ''); }
  function slot(index) {
    return { base: new Float32Array(4), written: new Float32Array(4), offset: index * 4, active: false };
  }
  // Project the relative quaternion onto the pitch/roll axes. q and -q denote the same pose.
  function velocity(q, bone, dt) {
    if (!bone || dt <= 0) return 0;
    const i=bone.offset, x=q[i], y=q[i+1], z=q[i+2], w=q[i+3];
    let pitch=0, roll=0;
    if (bone.sampled) {
      const p=bone.previous;
      const sign = p[0]*x+p[1]*y+p[2]*z+p[3]*w < 0 ? -1 : 1;
      const dx = p[3]*x-p[0]*w-p[1]*z+p[2]*y;
      const dz = p[3]*z-p[2]*w-p[0]*y+p[1]*x;
      const scale=sign * 2 / (RAD * dt);
      pitch=dx*scale; roll=dz*scale;
    } else if (!bone.previous) {
      bone.previous = new Float32Array(4);
    }
    const p=bone.previous;
    p[0]=x; p[1]=y; p[2]=z; p[3]=w; bone.sampled=true;
    bone.pitchRate=Number.isFinite(pitch) ? clamp(pitch,-20,20) : 0;
    bone.rollRate=Number.isFinite(roll) ? clamp(roll,-20,20) : 0;
  }
  // Compose a unit local delta after the sampled animation, preserving its twist and translation.
  function turn(q, bone, pitch, yaw, roll) {
    if (!bone || !Number.isFinite(pitch + yaw + roll)) return;
    const i = bone.offset, b = bone.base, out = bone.written;
    const x = b[0] = q[i], y = b[1] = q[i+1], z = b[2] = q[i+2], w = b[3] = q[i+3];
    const len = Math.sqrt(x*x + y*y + z*z + w*w);
    if (!(len > 0.0001) || !Number.isFinite(len)) return;
    const a = pitch*RAD*0.5, c = yaw*RAD*0.5, d = roll*RAD*0.5;
    const f = 1 / (len * Math.sqrt(1 + a*a + c*c + d*d));
    out[0] = q[i]   = (x + w*a + y*d - z*c)*f;
    out[1] = q[i+1] = (y + w*c + z*a - x*d)*f;
    out[2] = q[i+2] = (z + w*d + x*c - y*a)*f;
    out[3] = q[i+3] = (w - x*a - y*c - z*d)*f;
    bone.active = true;
  }
  class Life {
    constructor(adapter, random, loopPlayer) {
      this.adapter = adapter;
      this.random = random || Math.random;
      this.slots = [];
      this.parts = {};
      this.tails = [];
      const bones = adapter.model && adapter.model.bones || [];
      const sk = adapter.skeleton;
      this.rot = sk && sk.localRot;
      const names = new Map();
      const used = new Set();
      const count = this.rot ? Math.min(bones.length, this.rot.length / 4) : 0;
      for (let i = 0; i < count; ++i) {
        const b = bones[i];
        for (const n of [key(b.name),key(b.nameEn)]) if (n && !names.has(n)) names.set(n,i);
      }
      for (const part of Object.keys(aliases)) {
        for (const name of aliases[part]) {
          const n = names.get(name);
          if (n === undefined || used.has(n)) continue;
          used.add(n);
          this.parts[part] = slot(n);
          this.slots.push(this.parts[part]);
          break;
        }
      }
      // Only the first link of each accessory chain. Skip IK and helper bones. Defer to an active physics solver.
      const accessory = b => {
        if (!b || b.ik) return 0;
        const s = key(b.name) + ' ' + key(b.nameEn);
        if (/ik|捩|補助|操作|helper|dummy|先端|end|親/.test(s)) return 0;
        return /髪|髮|hair|前髪|ツインテ|ポニテ/.test(s) ? 1 : /スカート|skirt|裙/.test(s) ? 2 : 0;
      };
      for (let i = 0; i < count && this.tails.length < 20; ++i) {
        const b = bones[i], kind = accessory(b);
        if (!kind || used.has(i) || !(b.parentIndex >= 0 && b.parentIndex < count) ||
            accessory(bones[b.parentIndex]) === kind) continue;
        const bone = slot(i);
        bone.kind = kind;
        this.slots.push(bone);
        this.tails.push(bone);
      }
      this.face = [];
      const tracks = loopPlayer && loopPlayer.morphMap;
      const morphs = adapter.model && adapter.model.morphs || [];
      for (const type of ['blink','mouth']) {
        const pattern = type === 'blink' ? /^(まばたき|瞬き|blink|闭眼)$/ : /^(あ|口パク|mouthopen|moutha)$/;
        const idx = morphs.findIndex(m=>pattern.test(key(m.name)) || pattern.test(key(m.nameEn)));
        if (idx >= 0 && tracks && tracks.indexOf(idx) < 0) this.face.push({ idx, type, last: 0 });
      }
      this.enabled = null;
      this.time = this.weight = this.loopWeight = 0;
      this.eyeX = this.eyeY = this.headX = this.headY = 0;
      this.targetX = this.targetY = this.glanceEnd = 0;
      this.nextLook = 1.1 + this.random()*2;
      this.beatReady = true;
      this.shoulderBeat = 0;
      this.energy = this.floor = this.beat = this.beatSpeed = this.cooldown = 0;
      this.listen = this.think = this.touch = this.touchTarget = 0;
      this.replyAt = this.actionAfter = this.tapAfter = 0;
      this.wasListening = false;
      this.lastMood = 'neutral';
      this.hair = this.hairSpeed = this.skirt = this.skirtSpeed = 0;
      this.hairPitch = this.hpSpeed = this.skirtPitch = this.spSpeed = 0;
      this.lean = this.roll = this.startle = this.accentPitch = 0;
      this.tapSide = 1;
      this.releaseTarget = this.settle = this.spoken = this.expression = 0;
    }
    restore() {
      const q = this.rot;
      for (let j = 0; j < this.slots.length; j++) {
        const s = this.slots[j];
        if (!s.active) continue;
        const i = s.offset, a = s.written;
        if (q[i] === a[0] && q[i+1] === a[1] && q[i+2] === a[2] && q[i+3] === a[3]) {
          q.set(s.base,i);
        }
        s.active = false;
      }
    }
    tap(zone) {
      if (this.time < this.tapAfter) return;
      this.tapAfter = this.time + 0.55;
      this.tapSide *= -1;
      this.glanceEnd = this.time;
      this.nextLook = Math.max(this.nextLook, this.time + 1.1);
      this.touchTarget = zone === 'head' ? 1 : -0.62;
    }
    configure(enabled) {
      const a = this.adapter;
      if (this.enabled === enabled && a.idleEnabled === enabled) return;
      if (typeof a.setIdleEnabled === 'function') {
        a.setIdleEnabled(enabled, enabled && this.enabled !== true ? idleOptions : undefined);
      }
      this.weight = this.enabled === null && enabled ? 1 : 0;
      this.enabled = enabled;
    }
    step(seconds, params, mode, mood, listening, thinking, pointer, background, longFrame) {
      const a = this.adapter;
      const dt = clamp(Number.isFinite(seconds) ? seconds : 0, 0, 0.1);
      const idle = mode === 'none' || mode === 'idle';
      const loop = mode === 'loop';
      const secondary = idle && !longFrame && !background && !a.physicsEnabled && this.tails.length > 0 && dt > 0 && seconds <= 0.1;
      if (!secondary) {
        if (this.parts.head) this.parts.head.sampled=false;
        if (this.parts.chest) this.parts.chest.sampled=false;
        this.hair=this.hairSpeed=this.skirt=this.skirtSpeed=0;
        this.hairPitch=this.hpSpeed=this.skirtPitch=this.spSpeed=0;
      }
      if (!loop) this.loopWeight = 0;
      const mouth = clamp(Number.isFinite(params.mouthOpen) ? params.mouthOpen : 0, 0, 1);
      // Track the envelope during VMD without writing any pose or replaying old beats.
      // Compare a fast envelope with a slower baseline. A sustained vowel is not a train of nods.
      this.energy = follow(this.energy,mouth,dt,mouth > this.energy ? 0.07 : 0.18);
      this.floor = follow(this.floor,this.energy,dt,0.55);
      this.cooldown -= dt;
      // Consume each rise once, even if the cooldown ends mid-vowel.
      // Suppressed accents must not replay after the user takes control.
      const rise = this.energy - this.floor;
      if (rise < 0.055) this.beatReady = true;
      if (rise > 0.15 && this.beatReady) {
        this.beatReady = false;
        if ((idle || loop) && !background && !listening && !pointer && this.cooldown <= 0) {
          this.beatSpeed += 34 * clamp(rise*2,0.38,1);
          this.cooldown = 0.68 + this.random()*0.55;
        }
      }
      if (!idle && !loop) {
        // Consume mood edges while VMD owns the pose; do not replay them on release.
        this.lastMood = mood;
        this.shoulderBeat = this.beat = this.beatSpeed = 0;
        this.accentPitch = this.startle = this.touchTarget = this.touch = this.spoken = this.releaseTarget = this.settle = this.expression = 0;
        return;
      }
      this.time += dt;
      const t = this.time;
      if (loop && a.applyMorph) {
        for (let j=0;j<this.face.length;j++) {
          const f=this.face[j];
          const v=f.type==='blink' ? 1-params.eyeBlink : params.mouthOpen;
          if (Number.isFinite(v) && (v>0 || f.last>0)) {
            f.last=clamp(v,0,1);
            a.applyMorph(f.idx,f.last);
          }
        }
      }
      if (idle) {
        this.weight = Math.min(1, this.weight + dt / 0.55);
        if (typeof a.setIdleBlend === 'function' && this.lastBlend !== this.weight) {
          this.lastBlend = this.weight;
          a.setIdleBlend(smooth(this.weight));
        }
      }
      // Sample built-in idle / baked motion once, then add our deltas before skinning.
      if (idle && a.idle && typeof a._readIdleParams === 'function' && typeof a.updateAnimation === 'function') {
        a._readIdleParams(params);
        a.updateAnimation(dt);
      }
      if (!this.rot || this.rot !== a.skeleton.localRot) return;
      if (loop) this.loopWeight = Math.min(1, this.loopWeight + dt/0.7);
      const gain = loop ? 0.36*smooth(this.loopWeight) : smooth(this.weight);
      const speaking = mouth > 0.025 || this.energy > 0.065;
      // A quiet release after a phrase. A sustained vowel or a short gap cannot retrigger it.
      this.releaseTarget *= Math.exp(-dt/0.42);
      if (background || pointer || listening) {
        this.spoken = this.releaseTarget = 0;
      } else if (speaking) {
        this.spoken = Math.min(2,this.spoken+dt);
      } else {
        if (this.spoken > 0.65) this.releaseTarget = Math.min(1,this.spoken*0.65);
        this.spoken = 0;
      }
      this.settle = follow(this.settle,this.releaseTarget,dt,0.13);
      const tilt = mood === 'blush' || mood === 'shy' ? 1.25 :
        mood === 'smile' || mood === 'happy' ? -0.85 : mood === 'sad' || mood === 'tear' ? 0.65 : 0;
      this.expression = follow(this.expression,background || pointer ? 0 : tilt,dt,mood === 'neutral' && !pointer && !background ? 0.52 : 0.38);
      this.listen = follow(this.listen, listening && !speaking ? 1 : 0, dt, 0.28);
      this.think = follow(this.think, thinking && !speaking && !listening ? 1 : 0, dt, 0.45);
      if (listening && !this.wasListening) {
        this.replyAt = t + 1.1 + this.random()*0.7;
        this.glanceEnd = t;
      }
      if (!listening) this.replyAt = 0;
      this.wasListening = listening;
      // Discard a pending glance instead of replaying it when attention returns.
      if (listening || pointer || thinking || background) {
        this.glanceEnd = t;
        this.nextLook = Math.max(this.nextLook, t + 0.85);
      } else if (t >= this.nextLook) {
        this.targetX = (this.random() < 0.5 ? -1 : 1)*(0.32 + 0.5*this.random());
        this.targetY = (this.random()-0.5)*0.7;
        this.glanceEnd = t + 0.45 + this.random()*1.15;
        this.nextLook = this.glanceEnd + 2.4 + this.random()*4.3;
      }
      const glance = t < this.glanceEnd && !background && !listening ? (speaking ? 0.32 : 1) : 0;
      const x = pointer ? params.lookX || 0 : this.targetX*glance + this.think*0.42;
      const y = pointer ? params.lookY || 0 : this.targetY*glance + this.think*0.33;
      this.eyeX = follow(this.eyeX,clamp(x,-1,1),dt,0.075);
      this.eyeY = follow(this.eyeY,clamp(y,-1,1),dt,0.09);
      this.headX = follow(this.headX,pointer && idle ? 0 : this.eyeX,dt,0.26);
      this.headY = follow(this.headY,pointer && idle ? 0 : this.eyeY,dt,0.3);
      if (idle && !background && a.idle && typeof a.idle.triggerAction === 'function') {
        let action = '';
        if (listening && !pointer && t >= this.actionAfter && this.replyAt > 0 && t >= this.replyAt) {
          action = 'nod'; this.replyAt = t + 8 + this.random()*6;
        } else if (mood !== this.lastMood && !listening) {
          if (mood === 'happy') action = 'happyBounce';
          if (mood === 'blush' || mood === 'shy') action = 'thinkTilt';
        }
        if (action && t >= this.actionAfter && a.idle.triggerAction(action)) this.actionAfter = t+6;
      }
      // A single recoil settles even while the facial expression remains held.
      const free = !background && !pointer && !listening;
      if (!free || mood !== 'surprised') this.startle = 0;
      else if (this.lastMood !== mood) this.startle = 1;
      else this.startle *= Math.exp(-dt/0.32);
      const posture = mood === 'sad' ? 1.5 : mood === 'happy' ? -0.6 :
        free && mood === 'tear' ? 1.25 : free && mood === 'angry' ? 0.85 : -1.45*this.startle;
      this.lastMood = mood;
      this.touch = follow(this.touch,this.touchTarget,dt,0.12);
      this.touchTarget *= Math.exp(-dt/0.32);
      const priorLean = this.lean, priorRoll = this.roll;
      this.lean = follow(this.lean, this.listen*2.2 + this.energy*1.7 + this.touch*0.9 +
        posture,dt,this.startle > 0.2 ? 0.16 : 0.32);
      this.roll = follow(this.roll, this.think*2.4 + this.touch*2*this.tapSide + this.headX*1.4 + this.expression +
        Math.sin(t*1.07)*this.energy*1.3,dt,0.24);
      const steps = Math.max(1,Math.ceil(dt*90)), h = dt/steps;
      const q=this.rot, b=this.parts;
      let hx=0, hz=0, sx=0, sz=0;
      if (secondary) {
        const pitchRate=clamp((this.lean-priorLean)/dt,-12,12);
        const rollRate=clamp((this.roll-priorRoll)/dt,-12,12);
        velocity(q,b.head,dt); velocity(q,b.chest,dt);
        hx=10*pitchRate+6*(b.head ? b.head.pitchRate : 0);
        hz=10*rollRate+6*(b.head ? b.head.rollRate : 0);
        sx=3.8*pitchRate+3*(b.chest ? b.chest.pitchRate : 0);
        sz=3.8*rollRate+3*(b.chest ? b.chest.rollRate : 0);
      }
      for (let k=0;k<steps;k++) {
        this.beatSpeed -= h*(145*this.beat+17*this.beatSpeed);
        this.beat += h*this.beatSpeed;
        if (!secondary) continue;
        this.hairSpeed += h*(-105*this.hair-13*this.hairSpeed-hz);
        this.hair += h*this.hairSpeed;
        this.hpSpeed += h*(-105*this.hairPitch-13*this.hpSpeed-hx-1.9*this.beatSpeed);
        this.hairPitch += h*this.hpSpeed;
        this.skirtSpeed += h*(-56*this.skirt-10*this.skirtSpeed-sz);
        this.skirt += h*this.skirtSpeed;
        this.spSpeed += h*(-56*this.skirtPitch-10*this.spSpeed-sx);
        this.skirtPitch += h*this.spSpeed;
      }
      // Idle already owns breathing. In VMD loops the shoulders trail the chest
      // by about 140 ms. Counterbalance only the upper body, never root or legs.
      let breath = 0, shoulderBreath = 0, balance = 0;
      if (loop) {
        const phase = t*1.43 + 0.21*Math.sin(t*0.39);
        const delayed = phase - 0.20;
        breath = Math.sin(phase + 0.22*Math.sin(phase));
        shoulderBreath = Math.sin(delayed + 0.22*Math.sin(delayed));
        if (b.chest && (b.head || b.neck)) {
          balance = gain*0.46*Math.sin(t*0.49 + 0.27*Math.sin(t*0.19));
        }
      }
      // A short head reaction independent of the loop's attenuated body sway.
      // Never amplify breathing, speech beats, or the source VMD itself.
      const accent = free ? this.startle*1.65 + (mood === 'angry' ? -0.55 : mood === 'tear' ? -0.42 : 0) : 0;
      this.accentPitch = follow(this.accentPitch,accent,dt,this.startle > 0.2 ? 0.13 : 0.29);
      const accentGain = loop ? smooth(this.loopWeight)*0.66 : gain*0.46;
      const pitch = accentGain*this.accentPitch + gain*(this.headY*2.6 - this.beat - this.lean*0.58 + this.settle*0.48);
      const yaw = gain*this.headX*4.2, roll = gain*this.roll;
      const split = b.head && b.neck;
      turn(q,b.head,pitch*(split?0.68:1),yaw*(split?0.68:1),roll*0.75 - balance*(split?0.42:0.6));
      turn(q,b.neck,pitch*(split?0.32:1),yaw*(split?0.32:1),roll*0.25 - balance*(split?0.18:0.6));
      turn(q,b.chest,gain*(this.lean+this.beat*0.23+breath*0.95),yaw*0.23,balance-roll*0.23);
      const eyeGain = loop ? 0.7*smooth(this.loopWeight) : gain;
      const eyePitch = eyeGain*this.eyeY*4, eyeYaw = eyeGain*this.eyeX*6.5;
      if (b.eyes) turn(q,b.eyes,eyePitch,eyeYaw,0);
      else if (b.leftEye && b.rightEye) {
        turn(q,b.leftEye,eyePitch,eyeYaw,0); turn(q,b.rightEye,eyePitch,eyeYaw,0);
      }
      this.shoulderBeat = follow(this.shoulderBeat,free ? this.beat : 0,dt,0.11);
      const lift = gain*(this.touch*1.8+this.energy*0.7+this.shoulderBeat*0.24+shoulderBreath*0.85-this.settle*0.42);
      turn(q,b.left,0,0,lift); turn(q,b.right,0,0,-lift);
      turn(q,b.armL,gain*this.lean*0.38,0,-lift*0.45);
      turn(q,b.armR,gain*this.lean*0.34,0,lift*0.45);
      if (secondary) {
        for (let j=0;j<this.tails.length;j++) {
          const s=this.tails[j];
          const hair=s.kind===1, limit=hair ? 1.7 : 0.65;
          const pitch=hair ? this.hairPitch : this.skirtPitch;
          const roll=hair ? this.hair : this.skirt;
          turn(q,s,gain*0.5*clamp(pitch,-limit,limit),0,gain*clamp(roll,-limit,limit));
        }
      }
      a._poseDirty = true;
    }
  }
  root.PmxLife = Life;
})(window);
