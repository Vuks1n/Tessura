// Light rays falling from above the top edge onto a navy-black canvas, with film grain.
// WebGL1 fragment shader, rendered at reduced resolution and capped at 30 fps.
// Falls back to the static CSS gradient on .rays when WebGL is unavailable.

const FRAG = `
precision mediump float;
uniform vec2 uRes;
uniform float uTime;
uniform float uIntensity;

float hash(vec2 p) { return fract(sin(dot(p, vec2(127.1, 311.7))) * 43758.5453); }

// Angular streaks: a few incommensurate sine bands, sharpened into thin beams.
float beams(float a, float t) {
  float s = 0.0;
  s += pow(0.5 + 0.5 * sin(a * 23.0 + t * 0.21), 6.0) * 0.55;
  s += pow(0.5 + 0.5 * sin(a * 41.0 - t * 0.17 + 1.7), 10.0) * 0.45;
  s += pow(0.5 + 0.5 * sin(a * 13.0 + t * 0.11 + 4.1), 4.0) * 0.35;
  s += pow(0.5 + 0.5 * sin(a * 67.0 + t * 0.29 + 2.3), 14.0) * 0.30;
  return s;
}

void main() {
  vec2 p = gl_FragCoord.xy;
  p.y = uRes.y - p.y;                      // y grows downward, like the page
  vec2 src = vec2(uRes.x * 0.5, -uRes.y * 0.18);
  vec2 d = p - src;
  float dist = length(d) / uRes.y;
  float a = atan(d.x, d.y);                // 0 = straight down

  float sway = 0.035 * sin(uTime * 0.07);
  float cone = exp(-pow((a - sway) / 0.42, 2.0));          // wide fan of light
  float core = exp(-pow((a - sway) / 0.16, 2.0)) * 0.32;   // soft brighter middle
  float fall = exp(-dist * 1.15);                          // fades as it travels

  float light = (beams(a, uTime) * cone * 0.9 + core) * fall;
  light *= smoothstep(1.3, 0.2, dist);
  // a faint haze where the light enters, so the top edge glows instead of cutting off
  light += exp(-pow(length((p - vec2(uRes.x * 0.5, 0.0)) / vec2(uRes.x * 0.32, uRes.y * 0.22)), 2.0)) * 0.22;

  vec3 base = mix(vec3(0.020, 0.027, 0.051), vec3(0.012, 0.016, 0.031), clamp(p.y / uRes.y, 0.0, 1.0));
  vec3 tint = vec3(0.86, 0.89, 0.97);
  vec3 col = base + tint * light * 0.24 * uIntensity;

  // vignette toward the lower corners
  vec2 uv = p / uRes;
  col *= 1.0 - 0.35 * pow(length((uv - vec2(0.5, 0.35)) * vec2(1.1, 0.9)), 2.2);

  // grain + dither (also kills banding in the dark gradient)
  float g = hash(p + fract(uTime) * 91.7) - 0.5;
  col += g * 0.018;

  gl_FragColor = vec4(col, 1.0);
}`;

const VERT = `attribute vec2 pos; void main() { gl_Position = vec4(pos, 0.0, 1.0); }`;

export function startRays(canvas) {
  const gl = canvas.getContext('webgl', { antialias: false, alpha: false, preserveDrawingBuffer: false });
  if (!gl) return null;

  const compile = (type, src) => {
    const s = gl.createShader(type);
    gl.shaderSource(s, src);
    gl.compileShader(s);
    if (!gl.getShaderParameter(s, gl.COMPILE_STATUS)) throw new Error(gl.getShaderInfoLog(s));
    return s;
  };
  let prog;
  try {
    prog = gl.createProgram();
    gl.attachShader(prog, compile(gl.VERTEX_SHADER, VERT));
    gl.attachShader(prog, compile(gl.FRAGMENT_SHADER, FRAG));
    gl.linkProgram(prog);
    if (!gl.getProgramParameter(prog, gl.LINK_STATUS)) throw new Error(gl.getProgramInfoLog(prog));
  } catch (e) {
    console.warn('rays: shader failed, using CSS fallback', e);
    return null;
  }
  gl.useProgram(prog);

  const buf = gl.createBuffer();
  gl.bindBuffer(gl.ARRAY_BUFFER, buf);
  gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([-1, -1, 3, -1, -1, 3]), gl.STATIC_DRAW);
  const loc = gl.getAttribLocation(prog, 'pos');
  gl.enableVertexAttribArray(loc);
  gl.vertexAttribPointer(loc, 2, gl.FLOAT, false, 0, 0);

  const uRes = gl.getUniformLocation(prog, 'uRes');
  const uTime = gl.getUniformLocation(prog, 'uTime');
  const uIntensity = gl.getUniformLocation(prog, 'uIntensity');

  const SCALE = 0.6; // the light is soft; full resolution buys nothing
  const resize = () => {
    const w = Math.max(1, Math.round(canvas.clientWidth * SCALE));
    const h = Math.max(1, Math.round(canvas.clientHeight * SCALE));
    if (canvas.width !== w || canvas.height !== h) {
      canvas.width = w;
      canvas.height = h;
      gl.viewport(0, 0, w, h);
    }
  };

  const reduced = window.matchMedia('(prefers-reduced-motion: reduce)');
  let intensity = 1;
  let target = 1;
  let raf = 0;
  let last = 0;
  const t0 = performance.now();

  const draw = (now) => {
    resize();
    intensity += (target - intensity) * 0.06;
    gl.uniform2f(uRes, canvas.width, canvas.height);
    gl.uniform1f(uTime, reduced.matches ? 12.0 : (now - t0) / 1000);
    gl.uniform1f(uIntensity, intensity);
    gl.drawArrays(gl.TRIANGLES, 0, 3);
  };

  const loop = (now) => {
    raf = requestAnimationFrame(loop);
    if (now - last < 33) return; // ~30 fps is plenty for slow light
    last = now;
    draw(now);
  };

  const start = () => {
    cancelAnimationFrame(raf);
    if (reduced.matches) {
      draw(performance.now());
    } else {
      raf = requestAnimationFrame(loop);
    }
  };

  document.addEventListener('visibilitychange', () => {
    if (document.hidden) cancelAnimationFrame(raf);
    else if (!paused) start();
  });
  reduced.addEventListener('change', start);
  window.addEventListener('resize', () => reduced.matches && draw(performance.now()));
  canvas.classList.add('is-live');
  start();

  let paused = false;
  return {
    // Hidden in the tray: stop drawing entirely (0% CPU/GPU).
    pause() { paused = true; cancelAnimationFrame(raf); },
    resume() { if (paused) { paused = false; start(); } },
    // Brighten the light while work is happening, dim it when idle.
    setIntensity(v) {
      target = v;
      if (reduced.matches) {
        intensity = v;
        draw(performance.now());
      }
    },
  };
}
