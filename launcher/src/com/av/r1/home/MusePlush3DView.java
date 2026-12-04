package com.av.r1.home;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.opengl.GLES20;
import android.opengl.Matrix;
import android.util.Log;
import android.view.MotionEvent;

import java.nio.ByteBuffer;
import java.util.Random;

import static com.av.r1.home.AvatarMesh.spow;

/**
 * Real-time 60 fps Interactive 3D Muse Charm Companion for Rabbit R1 (OpenGL ES 2.0).
 *
 * Sculpted to match the Muse Charm aesthetic:
 * - Continuous seamless hooded plush silhouette (zero glued-on donut rim!) curving smoothly
 *   into a soft recessed pillowy squircle face with crisp hood-crease contact AO
 * - Multi-shell real-time procedural velvet micro-fur rendering (soft brushed pile + fuzzy backlit silhouette)
 * - Dramatic top-right softbox studio lighting with velvety chiaroscuro bottom falloff into obsidian
 * - Wide-set glossy obsidian bead eyes with upper-right catchlight, soft airbrushed rosy cheeks, dainty U-smile
 * - Curved seamless plush arms with signature friendly waving mitten paw + inner thumb nub
 * - Contextual 3D activity props:
 *     - PROP_LAPTOP: cozy over-ear headphones + sleek silver laptop (thinking / working / agent mode)
 *     - PROP_UMBRELLA: 3D red umbrella + soft rain streaks (weather / rain proactive cards)
 *     - PROP_NOTETAKER: glossy dark sunglasses + spiral notepad & pencil (LIVE memo recording)
 */
public final class MusePlush3DView extends GlAvatarView {
    private static final String TAG = "MusePlush3D";

    public static final int PROP_NONE = 0;
    public static final int PROP_LAPTOP = 1;
    public static final int PROP_UMBRELLA = 2;
    public static final int PROP_NOTETAKER = 3;

    public interface InteractionListener {
        void onPlushPoke(boolean bigJump);
    }

    public static final String[] FLEECE_NAMES = {
            "CREAM PLUSH",
            "MATCHA CLOUD",
            "PEACH MOCHI",
            "SKY CLOUD",
            "LAVENDER",
            "HONEY TEDDY",
            "MIDNIGHT YETI"
    };
    private static final float[][] FLEECE_COLORS = {
            {0.93f, 0.87f, 0.77f}, // Classic Muse Charm Ivory Cream
            {0.78f, 0.87f, 0.74f}, // Matcha Cloud
            {0.94f, 0.81f, 0.76f}, // Peach Mochi
            {0.76f, 0.85f, 0.92f}, // Sky Cloud
            {0.84f, 0.78f, 0.91f}, // Lavender
            {0.87f, 0.73f, 0.56f}, // Honey Teddy
            {0.26f, 0.27f, 0.33f}  // Midnight Yeti
    };
    private static final float[][] ACCENT_COLORS = {
            {0.95f, 0.74f, 0.36f}, // Warm Amber
            {0.48f, 0.86f, 0.58f}, // Matcha Mint
            {0.96f, 0.54f, 0.52f}, // Coral Blush
            {0.45f, 0.78f, 0.98f}, // Sky Cyan
            {0.84f, 0.62f, 0.96f}, // Lilac Glow
            {0.98f, 0.76f, 0.34f}, // Honey Gold
            {0.95f, 0.68f, 0.28f}  // Midnight Amber
    };

    // Interactive physics, props & appearance
    private volatile float pokeTrigger = 0f;
    private volatile float jumpFlipTrigger = 0f;
    private volatile float dizzyTrigger = 0f;
    private volatile float flipTumbleTrigger = 0f;
    private volatile float chargeTrigger = 0f;
    private volatile int forcedProp = PROP_NONE;
    private volatile boolean autoThinkLaptop = true;
    private volatile boolean interactiveEnabled = true;
    private volatile float bgR = 8f / 255f, bgG = 8f / 255f, bgB = 10f / 255f;
    private volatile float themeAccR = -1f, themeAccG = -1f, themeAccB = -1f;

    // Touch drag-to-spin & swipe-to-jump state
    private volatile float touchSpinImpulse = 0f;
    private volatile boolean fingerDragging = false;
    private float downX, downY, lastX, lastY;
    private long downMs = 0L;
    private boolean movedEnough = false;
    private InteractionListener interactionListener;

    public MusePlush3DView(Context ctx) {
        super(ctx, TAG, 6.0f, 1.85f);
    }

    @Override
    protected AvatarRenderThread createRenderThread(SurfaceTexture st, int w, int h, boolean startPaused) {
        return new RenderThread(st, w, h, startPaused);
    }

    /**
     * Restores per-screen settings before the host reuses this view on another
     * screen. Physics, outfit and the GL thread are kept.
     */
    public void resetForReuse() {
        interactionListener = null;
        interactiveEnabled = true;
        autoThinkLaptop = true;
        forcedProp = PROP_NONE;
        bgR = 8f / 255f; bgG = 8f / 255f; bgB = 10f / 255f;
        themeAccR = themeAccG = themeAccB = -1f;
        pacer.kick();
    }

    public void setInteractionListener(InteractionListener l) {
        this.interactionListener = l;
    }

    public void setInteractiveEnabled(boolean enabled) {
        this.interactiveEnabled = enabled;
    }

    public void setActivityProp(int prop) {
        if (prop != this.forcedProp) pacer.kick();
        this.forcedProp = prop;
    }

    public void setAutoThinkLaptop(boolean auto) {
        this.autoThinkLaptop = auto;
    }

    public void setBackgroundRgb(float r, float g, float b) {
        this.bgR = r;
        this.bgG = g;
        this.bgB = b;
        pacer.kick();
    }

    public void setThemeAccentColor(int argb) {
        this.themeAccR = ((argb >> 16) & 0xFF) / 255f;
        this.themeAccG = ((argb >> 8) & 0xFF) / 255f;
        this.themeAccB = (argb & 0xFF) / 255f;
        pacer.kick();
    }

    public void setOutfitIndex(int idx) {
        this.outfitOverride = (idx < 0) ? -1 : (idx % FLEECE_COLORS.length);
        pacer.kick();
    }

    public int getActiveOutfitIndex() {
        int ov = outfitOverride;
        if (ov >= 0 && ov < FLEECE_COLORS.length) return ov;
        return 0;
    }

    public void triggerPoke() { pokeTrigger = 1f; pacer.kick(); }
    public void triggerJumpFlip() { jumpFlipTrigger = 1f; pacer.kick(); }
    public void triggerDizzy() { dizzyTrigger = 1f; pacer.kick(); }
    public void triggerFlipTumble() { flipTumbleTrigger = 1f; pacer.kick(); }
    public void triggerChargeSurprise() { chargeTrigger = 1f; pokeTrigger = 1f; pacer.kick(); }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        if (!interactiveEnabled) return false;
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                pacer.kick();
                downX = lastX = ev.getX();
                downY = lastY = ev.getY();
                downMs = System.currentTimeMillis();
                movedEnough = false;
                fingerDragging = true;
                return true;
            case MotionEvent.ACTION_MOVE: {
                float dx = ev.getX() - lastX;
                lastX = ev.getX();
                lastY = ev.getY();
                if (Math.hypot(ev.getX() - downX, ev.getY() - downY) > 14f) {
                    movedEnough = true;
                }
                touchSpinImpulse += dx * 0.62f;
                pacer.kick();
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                fingerDragging = false;
                float totalDy = downY - ev.getY();
                float totalDx = Math.abs(ev.getX() - downX);
                long dt = System.currentTimeMillis() - downMs;
                if (totalDy > 70f && totalDy > totalDx * 1.4f && dt < 450L) {
                    triggerJumpFlip();
                    if (interactionListener != null) interactionListener.onPlushPoke(true);
                } else if (!movedEnough && dt < 350L) {
                    triggerPoke();
                    if (interactionListener != null) interactionListener.onPlushPoke(false);
                }
                return true;
            }
            default:
                return super.onTouchEvent(ev);
        }
    }

    // =========================================================================
    // Multi-Shell Velvet Plush Fur & Studio Face Shaders (OpenGL ES 2.0)
    // =========================================================================

    private static final String VERT_SHADER =
            "uniform mat4 uMVP;\n" +
            "uniform mat4 uModel;\n" +
            "uniform float uShellLayer;\n" +
            "uniform float uFurLen;\n" +
            "attribute vec3 aPos;\n" +
            "attribute vec3 aNorm;\n" +
            "attribute float aFur;\n" +
            "varying vec3 vWorldPos;\n" +
            "varying vec3 vWorldNorm;\n" +
            "varying vec3 vObjPos;\n" +
            "varying float vFurWeight;\n" +
            "void main() {\n" +
            "  vObjPos = aPos;\n" +
            "  vFurWeight = aFur;\n" +
            "  float h = uShellLayer * aFur;\n" +
            "  // Extrude fur shells along surface normal with gentle gravity comb droop\n" +
            "  vec3 displaced = aPos + aNorm * (h * uFurLen) + vec3(0.0, -0.014 * h * h, 0.0);\n" +
            "  vec4 wp = uModel * vec4(displaced, 1.0);\n" +
            "  vWorldPos = wp.xyz;\n" +
            "  vWorldNorm = normalize(mat3(uModel) * aNorm);\n" +
            "  gl_Position = uMVP * vec4(displaced, 1.0);\n" +
            "}\n";

    private static final int FUR_TEX_SIZE = 256;
    /** Octave-1 lattice cells per texture repeat; octave 2 uses twice as many (108/52 ~ 2). */
    private static final int FUR_TEX_CELLS = 64;
    /** Same strand frequencies as the old procedural noise: 52 cells/unit across, 22 down. */
    private static final String FUR_UV_XZ = Float.toString(88f / FUR_TEX_CELLS);
    private static final String FUR_UV_Y = Float.toString(40f / FUR_TEX_CELLS);
    /** Replaced at link time with the edge-AA line when derivatives are available. */
    private static final String EDGE_AA_MARKER = "  // EDGE_AA\n";
    private static final String EDGE_AA_LINE =
            "  if (uEdgeAA > 0.5) shellAlpha *= clamp(ndotv / max(fwidth(ndotv), 0.0001), 0.0, 1.0);\n";

    // mediump: faster ALU on the R1's PowerVR GE8320. Safe now that the fur
    // noise comes from a texture instead of large-constant hashing.
    private static final String FRAG_SHADER =
            "precision mediump float;\n" +
            "uniform vec3 uCamPos;\n" +
            "uniform vec3 uBaseColor;\n" +
            "uniform vec3 uRimColor;\n" +
            "uniform vec3 uEmissive;\n" +
            "uniform vec3 uBgColor;\n" +
            "uniform float uShininess;\n" +
            "uniform float uSpecStrength;\n" +
            "uniform float uRimStrength;\n" +
            "uniform float uRimPower;\n" +
            "uniform float uMatMode;\n" +    // >0: fleece, -1..-2: face+blush, 0: smooth solid, -5: laptop screen
            "uniform highp float uShellLayer;\n" + // highp: shared with the vertex shader. 0.0 = opaque base, 0.1..1.0 = translucent fur shell
            "uniform float uBottomFade;\n" + // 1.0 = Muse Charm bottom shadow vignette, 0.0 = off (jumping/props)
            "uniform float uLaptopGlow;\n" + // 0..1 soft cool-warm laptop bounce light on face & chest
            "uniform float uAlpha;\n" +
            "uniform float uEdgeAA;\n" +  // 1.0 = analytic silhouette AA (eyes, mouth); needs derivatives
            "uniform sampler2D uFurTex;\n" +
            "varying vec3 vWorldPos;\n" +
            "varying vec3 vWorldNorm;\n" +
            "varying vec3 vObjPos;\n" +
            "varying float vFurWeight;\n" +
            "\n" +
            "// Fine combed velvet-plush strand field: two octaves of value noise, precomputed\n" +
            "// into a tileable texture and read on the front (XY) and side (ZY) planes.\n" +
            "float velvetFur(vec3 p) {\n" +
            "  float a = p.x * p.x;\n" +
            "  float b = p.z * p.z;\n" +
            "  float side = smoothstep(0.3, 0.7, a / (a + b + 0.0001));\n" +
            "  float f = texture2D(uFurTex, vec2(p.x * " + FUR_UV_XZ + ", p.y * " + FUR_UV_Y + ")).r;\n" +
            "  float s = texture2D(uFurTex, vec2(p.z * " + FUR_UV_XZ + " + 0.37, p.y * " + FUR_UV_Y + " + 0.21)).r;\n" +
            "  return mix(f, s, side);\n" +
            "}\n" +
            "void main() {\n" +
            "  vec3 N = normalize(vWorldNorm);\n" +
            "  vec3 V = normalize(uCamPos - vWorldPos);\n" +
            "  float ndotv = max(dot(N, V), 0.0);\n" +
            "\n" +
            "  // Per-pixel analytical squircle face opening on the continuous hooded body (ZERO polygon seam!)\n" +
            "  float sqD = 9.0;\n" +
            "  float faceMask = 0.0;\n" +
            "  vec2 faceLocal = vec2(0.0);\n" +
            "  if (uMatMode > 1.5 && vObjPos.z > 0.10) {\n" +
            "    faceLocal = vec2(vObjPos.x, vObjPos.y - 0.515);\n" +
            "    vec2 fuv = abs(vec2(faceLocal.x / 0.348, faceLocal.y / 0.278));\n" +
            "    sqD = pow(pow(fuv.x, 2.45) + pow(fuv.y, 2.45), 1.0 / 2.45);\n" +
            "    faceMask = 1.0 - smoothstep(0.985, 1.015, sqD);\n" +
            "  }\n" +
            "\n" +
            "  // Multi-shell translucent velvet fur pass\n" +
            "  float shellAlpha = uAlpha;\n" +
            "  float strand = 0.5;\n" +
            "  if (uShellLayer > 0.001) {\n" +
            "    if (vFurWeight < 0.04) discard;\n" +
            "    float hoodEdge = (uMatMode > 1.5 && vObjPos.z > 0.10) ? smoothstep(0.985, 1.065, sqD) : 1.0;\n" +
            "    if (hoodEdge < 0.02) discard;\n" +
            "    strand = velvetFur(vObjPos);\n" +
            "    float effectiveH = uShellLayer / max(0.25, vFurWeight * hoodEdge);\n" +
            "    float density = smoothstep(effectiveH * 0.80 - 0.10, effectiveH * 0.80 + 0.26, strand);\n" +
            "    float rimBoost = pow(1.0 - ndotv, 1.35);\n" +
            "    shellAlpha = density * hoodEdge * mix(0.30, 0.80, rimBoost) * (1.0 - uShellLayer * uShellLayer * 0.70) * uAlpha;\n" +
            "    if (shellAlpha < 0.025) discard;\n" +
            "  }\n" +
            "\n" +
            "  // Soft top-right-front studio softbox key light (matches Muse Charm photo exactly)\n" +
            "  vec3 L1 = normalize(vec3(0.42, 0.80, 0.78));\n" +
            "  float isFleece = (uMatMode > 0.1) ? (1.0 - faceMask) : 0.0;\n" +
            "  float wrap = mix(0.28, 0.52, isFleece);\n" +
            "  float diff1 = max((dot(N, L1) + wrap) / (1.0 + wrap), 0.0);\n" +
            "  vec3 L2 = normalize(vec3(-0.72, 0.18, 0.52));\n" +
            "  float diff2 = max((dot(N, L2) + 0.25) / 1.25, 0.0);\n" +
            "\n" +
            "  vec3 base = uBaseColor;\n" +
            "  if (uMatMode > 0.1) {\n" +
            "    // Plush fleece coat with fine brushed grain + root-to-tip occlusion\n" +
            "    float grain = (uShellLayer > 0.001) ? strand : velvetFur(vObjPos);\n" +
            "    float aoRoot = mix(0.86, 1.07, uShellLayer);\n" +
            "    vec3 furBase = uBaseColor * aoRoot * (0.94 + grain * 0.13);\n" +
            "    // Subtle plush seam contact shadow right where hood curls into face opening\n" +
            "    if (uMatMode > 1.5 && vObjPos.z > 0.10) {\n" +
            "      float seamShade = exp(-pow((sqD - 1.005) / 0.042, 2.0));\n" +
            "      furBase *= (1.0 - 0.16 * seamShade);\n" +
            "    }\n" +
            "    if (faceMask > 0.001) {\n" +
            "      // Smooth luminous porcelain-peach face skin + airbrushed rosy cheeks + delicate hood crease AO\n" +
            "      float blushBoost = max(0.0, uMatMode - 2.0);\n" +
            "      vec3 skin = vec3(1.00, 0.915, 0.805);\n" +
            "      vec2 cp = vec2((abs(faceLocal.x) - 0.186) * 1.04, (faceLocal.y + 0.070) * 1.24);\n" +
            "      float blush = exp(-dot(cp, cp) * 58.0) * (0.45 + blushBoost * 0.34);\n" +
            "      skin = mix(skin, vec3(0.96, 0.55, 0.52), clamp(blush, 0.0, 0.75));\n" +
            "      float creaseAo = smoothstep(0.76, 1.005, sqD);\n" +
            "      float dirWeight = 0.70 + max(0.0, faceLocal.y * 1.25) - faceLocal.x * 0.50;\n" +
            "      skin *= mix(vec3(1.0), vec3(0.80, 0.69, 0.60), clamp(creaseAo * 0.78 * dirWeight, 0.0, 0.74));\n" +
            "      base = mix(furBase, skin, faceMask);\n" +
            "    } else {\n" +
            "      base = furBase;\n" +
            "    }\n" +
            "  }\n" +
            "\n" +
            "  // Studio softbox specular & velvety grazing plush sheen\n" +
            "  vec3 H1 = normalize(L1 + V);\n" +
            "  float spec1 = pow(max(dot(N, H1), 0.0), uShininess) * uSpecStrength;\n" +
            "  float fresnel = pow(1.0 - ndotv, uRimPower) * uRimStrength * mix(0.25, 1.0, isFleece);\n" +
            "  float velvetSheen = isFleece * pow(1.0 - ndotv, 2.15) * mix(0.20, 0.34, uShellLayer);\n" +
            "\n" +
            "  // Sculptural chiaroscuro: luminous upper crown, rich warm taupe shadow underneath\n" +
            "  float hemi = clamp(0.5 + 0.5 * N.y, 0.0, 1.0);\n" +
            "  float verticalLight = mix(1.0, smoothstep(-1.25, 0.40, vWorldPos.y), uBottomFade * 0.60);\n" +
            "  vec3 ambLow = mix(vec3(0.19, 0.175, 0.16), vec3(0.28, 0.25, 0.22), faceMask);\n" +
            "  vec3 ambHi  = mix(vec3(0.36, 0.34, 0.32), vec3(0.42, 0.39, 0.36), faceMask);\n" +
            "  vec3 ambient = base * mix(ambLow, ambHi, hemi) * mix(verticalLight, 1.0, faceMask);\n" +
            "  vec3 keyCol  = vec3(1.02, 0.96, 0.88) * (diff1 * mix(0.82, 0.72, faceMask) * mix(verticalLight, 1.0, faceMask));\n" +
            "  vec3 fillCol = vec3(0.62, 0.58, 0.56) * (diff2 * mix(0.16, 0.22, faceMask) * mix(verticalLight, 1.0, faceMask));\n" +
            "  vec3 rim     = (uRimColor * fresnel + mix(base, vec3(1.0, 0.96, 0.89), 0.55) * velvetSheen) * verticalLight;\n" +
            "\n" +
            "  // Optional subtle glowing bounce light from the laptop screen when working\n" +
            "  vec3 bounce = vec3(0.0);\n" +
            "  if (uLaptopGlow > 0.01) {\n" +
            "    vec3 Llap = normalize(vec3(0.28, -0.35, 0.90) - vWorldPos);\n" +
            "    float lapDiff = max(dot(N, Llap), 0.0);\n" +
            "    bounce = base * vec3(0.40, 0.44, 0.50) * lapDiff * uLaptopGlow * 0.55;\n" +
            "  }\n" +
            "\n" +
            "  float scatter = isFleece * (1.0 - abs(dot(N, L1))) * 0.10;\n" +
            "  vec3 color = ambient + base * (keyCol + fillCol) + base * vec3(1.0, 0.86, 0.72) * scatter\n" +
            "      + vec3(1.0, 0.98, 0.95) * spec1 + rim + bounce + uEmissive;\n" +
            "\n" +
            "  // Seamless Muse Charm bottom shadow fade into obsidian background\n" +
            "  if (uBottomFade > 0.01) {\n" +
            "    float bottomMask = smoothstep(-0.98, -0.26, vWorldPos.y);\n" +
            "    color = mix(uBgColor, color, mix(1.0, bottomMask, uBottomFade));\n" +
            "  }\n" +
            EDGE_AA_MARKER +
            "  gl_FragColor = vec4(color, shellAlpha);\n" +
            "}\n";

    // =========================================================================
    // Procedural 3D Plush & Prop Mesh Builders (with per-vertex Fur Weight!)
    // =========================================================================

    private static float smoothstep(float edge0, float edge1, float x) {
        float t = Math.max(0f, Math.min(1f, (x - edge0) / (edge1 - edge0)));
        return t * t * (3f - 2f * t);
    }

    /**
     * Exact continuous Muse Charm hooded plush onesie body:
     * - Rounded cozy hood dome on top (slightly narrower than belly)
     * - Subtle gentle neck/collar curve below the chin
     * - Plump pear torso below fading gracefully into shadow
     * - Seamless inward-curling recessed squircle face opening (NO bulky donut torus!)
     * - Smooth per-vertex fur mask so micro-fur softly borders the face without poking inside
     */
    private static AvatarMesh buildPlushBody(int stacks, int slices) {
        int verts = (stacks + 1) * (slices + 1);
        float[] pos = new float[verts * 3];
        float[] norm = new float[verts * 3];
        float[] fur = new float[verts];
        short[] idx = new short[stacks * slices * 6];

        final float faceCY = 0.510f;
        final float faceFW = 0.352f;
        final float faceFH = 0.272f;

        int p = 0;
        int fi = 0;
        for (int i = 0; i <= stacks; i++) {
            double u = -Math.PI * 0.495 + (Math.PI * 0.990) * i / stacks;
            float s = (float) Math.sin(u);   // -1 (bottom) .. +1 (top)
            float c = (float) Math.cos(u);

            // Height profile with soft rounded dome crown & stable base
            float y = 1.04f * spow(s, 0.80f);

            // Head-to-neck-to-belly silhouette measured from the Muse Charm reference:
            // Rounded hood width ~0.56 around y=+0.55, gentle collar taper around y=+0.15,
            // plump belly swelling to ~0.64 around y=-0.35
            float collarDip = -0.044f * (float) Math.exp(-Math.pow((y - 0.14f) / 0.22f, 2.0));
            float bellySwell = 0.105f * (float) Math.exp(-Math.pow((y + 0.35f) / 0.46f, 2.0));
            float crownSoft = 1.0f - 0.035f * Math.max(0f, s);
            float baseRx = (0.575f * crownSoft + collarDip + bellySwell);
            float baseRz = (0.520f * crownSoft + collarDip * 0.65f + bellySwell * 0.82f);

            float rx = baseRx * spow(c, 0.60f);
            float rz = baseRz * spow(c, 0.62f);

            for (int j = 0; j <= slices; j++) {
                double v = -Math.PI + (2.0 * Math.PI) * j / slices;
                float cv = (float) Math.cos(v);
                float sv = (float) Math.sin(v);

                float x = rx * cv;
                float z = rz * sv;
                float fw = 1.0f;

                // Subtle gentle anatomical face recess (zero steep cliff -> zero diagonal triangle aliasing!)
                if (sv > 0.10f && y > 0.05f) {
                    float fx = Math.abs(x / faceFW);
                    float fy = Math.abs((y - faceCY) / faceFH);
                    float sqD = (float) Math.pow(Math.pow(fx, 2.45) + Math.pow(fy, 2.45), 1.0 / 2.45);

                    // Soft continuous plush hood cushion outside the opening, gentle shallow recess inside
                    float lipPuff = (float) Math.exp(-Math.pow((sqD - 1.12f) / 0.24f, 2.0)) * 0.022f;
                    float recess = smoothstep(1.16f, 0.72f, sqD);
                    z += lipPuff - 0.042f * recess;

                    // Per-vertex fur length ramps softly outside face border (exact clipping done per-pixel in frag!)
                    fw = smoothstep(0.92f, 1.12f, sqD);
                }

                // Gentle plump belly cushion below the face
                if (sv > 0f && y < 0.08f && y > -0.82f) {
                    float by = (y + 0.32f) / 0.45f;
                    z += 0.050f * sv * Math.max(0f, 1f - by * by);
                }

                pos[p] = x; pos[p + 1] = y; pos[p + 2] = z;
                fur[fi++] = fw;
                p += 3;
            }
        }

        computeGridNormals(pos, norm, stacks, slices, true);
        fillGridIndices(idx, stacks, slices, false);
        return new AvatarMesh(pos, norm, fur, idx);
    }

    /**
     * Smooth pillowy soft-squircle face cushion curved to conform cleanly behind the hood brow!
     */
    private static AvatarMesh buildFacePad(int stacks, int slices) {
        int verts = (stacks + 1) * (slices + 1);
        float[] pos = new float[verts * 3];
        float[] norm = new float[verts * 3];
        float[] fur = new float[verts];
        short[] idx = new short[stacks * slices * 6];

        final float rx = 0.362f;
        final float ry = 0.280f;
        final float rz = 0.115f;

        int p = 0;
        int fi = 0;
        for (int i = 0; i <= stacks; i++) {
            double u = -Math.PI * 0.495 + (Math.PI * 0.990) * i / stacks;
            float su = (float) Math.sin(u);
            float cu = (float) Math.cos(u);
            float c1 = spow(cu, 0.80f);
            float s1 = spow(su, 0.80f);
            for (int j = 0; j <= slices; j++) {
                double v = -Math.PI + (2.0 * Math.PI) * j / slices;
                float cv = (float) Math.cos(v);
                float sv = (float) Math.sin(v);
                float x = rx * c1 * spow(cv, 0.80f);
                float y = ry * s1;
                // Bend top forehead & outer cheeks gently back so they tuck seamlessly under the rounded plush hood!
                float nx = x / rx;
                float ny = y / ry;
                float wrapBack = -0.055f * ny * ny - 0.032f * Math.max(0f, ny) - 0.035f * nx * nx;
                float z = rz * c1 * spow(sv, 0.82f) + wrapBack;
                pos[p] = x; pos[p + 1] = y; pos[p + 2] = z;
                fur[fi++] = 0f;
                p += 3;
            }
        }
        computeGridNormals(pos, norm, stacks, slices, true);
        fillGridIndices(idx, stacks, slices, false);
        return new AvatarMesh(pos, norm, fur, idx);
    }

    /**
     * Organic swept curved plush arm with rounded mitten paw.
     * When wavingPose == true, sculpts the iconic Muse Charm J-curved raised waving arm
     * complete with the cute plush inner thumb nub!
     */
    private static AvatarMesh buildCurvedPlushArm(boolean wavingPose, int segs, int slices) {
        return buildCurvedPlushArm(wavingPose, segs, slices, false);
    }

    /** mirrorX builds the resting arm for the viewer's right side (a mirror of the left one). */
    private static AvatarMesh buildCurvedPlushArm(boolean wavingPose, int segs, int slices, boolean mirrorX) {
        int verts = (segs + 1) * (slices + 1);
        float[] pos = new float[verts * 3];
        float[] norm = new float[verts * 3];
        float[] fur = new float[verts];
        short[] idx = new short[segs * slices * 6];

        // Cubic Bezier control points in arm-local space (origin at shoulder pivot)
        float p0x, p0y, p0z, p1x, p1y, p1z, p2x, p2y, p2z, p3x, p3y, p3z;
        if (wavingPose) {
            // Viewer's right arm: sweeps smoothly out from torso, curves gracefully UP into friendly waving mitten!
            p0x = 0.00f; p0y = 0.00f; p0z = 0.00f;
            p1x = 0.23f; p1y = -0.10f; p1z = 0.03f;
            p2x = 0.37f; p2y = 0.13f; p2z = 0.06f;
            p3x = 0.33f; p3y = 0.47f; p3z = 0.09f;
        } else {
            // Viewer's left arm: smooth natural slope flowing out of the torso shoulder (zero bump!)
            p0x = 0.00f; p0y = 0.00f; p0z = 0.00f;
            p1x = -0.17f; p1y = -0.22f; p1z = 0.02f;
            p2x = -0.32f; p2y = -0.49f; p2z = 0.05f;
            p3x = -0.37f; p3y = -0.74f; p3z = 0.08f;
        }
        if (mirrorX) { p0x = -p0x; p1x = -p1x; p2x = -p2x; p3x = -p3x; }

        int p = 0;
        int fi = 0;
        for (int i = 0; i <= segs; i++) {
            float t = (float) i / segs;
            float omt = 1f - t;

            // Bezier position C(t)
            float cx = omt*omt*omt*p0x + 3*omt*omt*t*p1x + 3*omt*t*t*p2x + t*t*t*p3x;
            float cy = omt*omt*omt*p0y + 3*omt*omt*t*p1y + 3*omt*t*t*p2y + t*t*t*p3y;
            float cz = omt*omt*omt*p0z + 3*omt*omt*t*p1z + 3*omt*t*t*p2z + t*t*t*p3z;

            // Bezier tangent T(t)
            float tx = 3*omt*omt*(p1x-p0x) + 6*omt*t*(p2x-p1x) + 3*t*t*(p3x-p2x);
            float ty = 3*omt*omt*(p1y-p0y) + 6*omt*t*(p2y-p1y) + 3*t*t*(p3y-p2y);
            float tz = 3*omt*omt*(p1z-p0z) + 6*omt*t*(p2z-p1z) + 3*t*t*(p3z-p2z);
            float tl = (float) Math.sqrt(tx*tx + ty*ty + tz*tz);
            if (tl < 1e-5f) { ty = 1f; tl = 1f; }
            tx /= tl; ty /= tl; tz /= tl;

            // Stable Bishop-style frame using +Z reference
            float bx = ty * 1f - tz * 0f;
            float by = tz * 0f - tx * 1f;
            float bz = 0f;
            float bl = (float) Math.sqrt(bx*bx + by*by + bz*bz);
            if (bl < 1e-4f) { bx = 1f; by = 0f; bz = 0f; bl = 1f; }
            bx /= bl; by /= bl; bz /= bl;
            // N = T x B (roughly +Z)
            float nx = ty*bz - tz*by;
            float ny = tz*bx - tx*bz;
            float nz = tx*by - ty*bx;

            // Soft plush limb radius profile with hemispherical rounded caps at both ends
            float capStart = (t < 0.08f) ? (float) Math.sqrt(Math.max(0.01f, 1f - Math.pow((0.08f - t) / 0.08f, 2.0))) : 1f;
            float capEnd   = (t > 0.78f) ? (float) Math.sqrt(Math.max(0.005f, 1f - Math.pow((t - 0.78f) / 0.22f, 2.0))) : 1f;
            float baseR = wavingPose
                    ? (0.168f - 0.015f * t + 0.022f * (float) Math.sin(t * Math.PI))
                    : (0.170f - 0.036f * t);
            float r = baseR * capStart * capEnd;
            // Slightly compress Z on the waving mitten paw so it looks flat & cute like ref_hand.png
            float rZScale = wavingPose ? (0.86f - 0.08f * t) : 0.92f;

            for (int j = 0; j <= slices; j++) {
                double ang = 2.0 * Math.PI * j / slices;
                float ca = (float) Math.cos(ang);
                float sa = (float) Math.sin(ang);

                float vx = cx + (bx * ca + nx * sa * rZScale) * r;
                float vy = cy + (by * ca + ny * sa * rZScale) * r;
                float vz = cz + (bz * ca + nz * sa * rZScale) * r;

                // Subtle soft mitten-paw thumb contour on the waving arm (inner side facing face)
                if (wavingPose && t > 0.56f && t < 0.88f) {
                    float thumbT = (t - 0.72f) / 0.14f;
                    float radial = Math.max(0f, -ca); // inner (-X) side of paw
                    float lobe = (float) Math.exp(-thumbT * thumbT * 1.8f) * radial * radial;
                    vx -= 0.048f * lobe;
                    vy += 0.025f * lobe;
                    vz += 0.018f * lobe;
                }

                pos[p] = vx; pos[p + 1] = vy; pos[p + 2] = vz;
                fur[fi++] = 1.0f;
                p += 3;
            }
        }

        // Compute outward normals via finite differences along curve & ring
        int stride = slices + 1;
        for (int i = 0; i <= segs; i++) {
            int im = Math.max(0, i - 1);
            int ip = Math.min(segs, i + 1);
            for (int j = 0; j <= slices; j++) {
                int jm = (j == 0) ? (slices - 1) : (j - 1);
                int jp = (j == slices) ? 1 : (j + 1);

                int idxUp = (ip * stride + j) * 3;
                int idxDn = (im * stride + j) * 3;
                int idxRt = (i * stride + jp) * 3;
                int idxLt = (i * stride + jm) * 3;
                int dst = (i * stride + j) * 3;

                float dux = pos[idxUp] - pos[idxDn];
                float duy = pos[idxUp + 1] - pos[idxDn + 1];
                float duz = pos[idxUp + 2] - pos[idxDn + 2];

                float dvx = pos[idxRt] - pos[idxLt];
                float dvy = pos[idxRt + 1] - pos[idxLt + 1];
                float dvz = pos[idxRt + 2] - pos[idxLt + 2];

                float nnx = duy * dvz - duz * dvy;
                float nny = duz * dvx - dux * dvz;
                float nnz = dux * dvy - duy * dvx;
                float nl = (float) Math.sqrt(nnx*nnx + nny*nny + nnz*nnz);
                if (nl < 1e-5f) {
                    norm[dst] = 0f; norm[dst + 1] = (i > segs / 2) ? 1f : -1f; norm[dst + 2] = 0f;
                } else {
                    // Compare against ring center direction to ensure strictly outward normal
                    int opp = (i * stride + ((j + slices / 2) % slices)) * 3;
                    float ox = pos[dst] - pos[opp];
                    float oy = pos[dst + 1] - pos[opp + 1];
                    float oz = pos[dst + 2] - pos[opp + 2];
                    float sgn = (nnx * ox + nny * oy + nnz * oz < 0f) ? -1f : 1f;
                    norm[dst] = sgn * nnx / nl;
                    norm[dst + 1] = sgn * nny / nl;
                    norm[dst + 2] = sgn * nnz / nl;
                }
            }
        }
        fillGridIndices(idx, segs, slices, false);
        return new AvatarMesh(pos, norm, fur, idx);
    }

    private static AvatarMesh buildSuperEllipsoid(float rx, float ry, float rz, float e1, float e2, int stacks, int slices, float furW) {
        int verts = (stacks + 1) * (slices + 1);
        float[] pos = new float[verts * 3];
        float[] norm = new float[verts * 3];
        float[] fur = new float[verts];
        short[] idx = new short[stacks * slices * 6];
        int p = 0, fi = 0;
        for (int i = 0; i <= stacks; i++) {
            double u = -Math.PI * 0.498 + (Math.PI * 0.996) * i / stacks;
            float cu = (float) Math.cos(u);
            float su = (float) Math.sin(u);
            float c1 = spow(cu, e1);
            float s1 = spow(su, e1);
            float nc1 = spow(cu, 2f - e1);
            float ns1 = spow(su, 2f - e1);
            for (int j = 0; j <= slices; j++) {
                double v = -Math.PI + (2.0 * Math.PI) * j / slices;
                float cv = (float) Math.cos(v);
                float sv = (float) Math.sin(v);
                float x = rx * c1 * spow(cv, e2);
                float y = ry * s1;
                float z = rz * c1 * spow(sv, e2);
                float nx = (nc1 * spow(cv, 2f - e2)) / rx;
                float ny = ns1 / ry;
                float nz = (nc1 * spow(sv, 2f - e2)) / rz;
                float nl = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
                if (nl < 1e-5f) { nx = 0f; ny = 1f; nz = 0f; nl = 1f; }
                pos[p] = x; pos[p + 1] = y; pos[p + 2] = z;
                norm[p] = nx / nl; norm[p + 1] = ny / nl; norm[p + 2] = nz / nl;
                fur[fi++] = furW;
                p += 3;
            }
        }
        fillGridIndices(idx, stacks, slices, false);
        return new AvatarMesh(pos, norm, fur, idx);
    }

    /**
     * Crisp flat-faced 3D slab (24 verts with exact perpendicular face normals) for sleek aluminum laptop & notepad!
     */
    private static AvatarMesh buildFlatSlabMesh() {
        float[] pos = {
                // +Z front
                -1,-1, 1,  1,-1, 1,  1, 1, 1, -1, 1, 1,
                // -Z back
                 1,-1,-1, -1,-1,-1, -1, 1,-1,  1, 1,-1,
                // +X right
                 1,-1, 1,  1,-1,-1,  1, 1,-1,  1, 1, 1,
                // -X left
                -1,-1,-1, -1,-1, 1, -1, 1, 1, -1, 1,-1,
                // +Y top
                -1, 1, 1,  1, 1, 1,  1, 1,-1, -1, 1,-1,
                // -Y bottom
                -1,-1,-1,  1,-1,-1,  1,-1, 1, -1,-1, 1
        };
        float[] norm = {
                 0, 0, 1,  0, 0, 1,  0, 0, 1,  0, 0, 1,
                 0, 0,-1,  0, 0,-1,  0, 0,-1,  0, 0,-1,
                 1, 0, 0,  1, 0, 0,  1, 0, 0,  1, 0, 0,
                -1, 0, 0, -1, 0, 0, -1, 0, 0, -1, 0, 0,
                 0, 1, 0,  0, 1, 0,  0, 1, 0,  0, 1, 0,
                 0,-1, 0,  0,-1, 0,  0,-1, 0,  0,-1, 0
        };
        float[] fur = new float[24];
        short[] idx = new short[36];
        for (int f = 0; f < 6; f++) {
            short b = (short) (f * 4);
            int k = f * 6;
            idx[k] = b; idx[k + 1] = (short)(b + 1); idx[k + 2] = (short)(b + 2);
            idx[k + 3] = b; idx[k + 4] = (short)(b + 2); idx[k + 5] = (short)(b + 3);
        }
        return new AvatarMesh(pos, norm, fur, idx);
    }

    /**
     * Rounded 3D box (superellipsoid with tight corners) for sunglasses lenses & rounded accessories.
     */
    private static AvatarMesh buildRoundedBox(float rx, float ry, float rz) {
        return buildSuperEllipsoid(rx, ry, rz, 0.22f, 0.22f, 12, 16, 0f);
    }

    /**
     * Curved headband arch (half-torus in XY plane) for the cozy over-ear headphones (Image 4!).
     */
    private static AvatarMesh buildHeadbandArch(float rx, float ry, float tubeRx, float tubeRz, int segsU, int segsV) {
        int verts = (segsU + 1) * (segsV + 1);
        float[] pos = new float[verts * 3];
        float[] norm = new float[verts * 3];
        float[] fur = new float[verts];
        short[] idx = new short[segsU * segsV * 6];
        int p = 0, fi = 0;
        for (int i = 0; i <= segsU; i++) {
            double u = -0.06 + (Math.PI + 0.12) * i / segsU; // arches smoothly from right ear over crown to left ear
            float cu = (float) Math.cos(u);
            float su = (float) Math.sin(u);
            float cx = rx * cu;
            float cy = ry * su;
            for (int j = 0; j <= segsV; j++) {
                double v = 2.0 * Math.PI * j / segsV;
                float cv = (float) Math.cos(v);
                float sv = (float) Math.sin(v);
                float nx = cu * cv;
                float ny = su * cv;
                float nz = sv;
                pos[p] = cx + tubeRx * nx;
                pos[p + 1] = cy + tubeRx * ny;
                pos[p + 2] = tubeRz * nz;
                norm[p] = nx; norm[p + 1] = ny; norm[p + 2] = nz;
                fur[fi++] = 0f;
                p += 3;
            }
        }
        fillGridIndices(idx, segsU, segsV, true);
        return new AvatarMesh(pos, norm, fur, idx);
    }

    /**
     * Scalloped 3D umbrella canopy dome for weather/rain proactive briefings (Image 1!).
     */
    private static AvatarMesh buildUmbrellaCanopy(float radius, float height, int rings, int panels) {
        int slices = panels * 4;
        int verts = (rings + 1) * (slices + 1);
        float[] pos = new float[verts * 3];
        float[] norm = new float[verts * 3];
        float[] fur = new float[verts];
        short[] idx = new short[rings * slices * 6];
        int p = 0, fi = 0;
        for (int i = 0; i <= rings; i++) {
            float t = (float) i / rings; // 0 = apex, 1 = outer rim
            float r = radius * (float) Math.sin(t * Math.PI * 0.5);
            float y = height * (float) Math.cos(t * Math.PI * 0.5);
            for (int j = 0; j <= slices; j++) {
                double ang = 2.0 * Math.PI * j / slices;
                float scallop = 1.0f + 0.045f * t * t * (float) Math.abs(Math.sin(ang * panels * 0.5));
                float x = r * scallop * (float) Math.cos(ang);
                float z = r * scallop * (float) Math.sin(ang);
                float yy = y - 0.035f * t * t * (1f - (float) Math.abs(Math.sin(ang * panels * 0.5)));
                pos[p] = x; pos[p + 1] = yy; pos[p + 2] = z;
                fur[fi++] = 0f;
                p += 3;
            }
        }
        computeGridNormals(pos, norm, rings, slices, true);
        fillGridIndices(idx, rings, slices, false);
        return new AvatarMesh(pos, norm, fur, idx);
    }

    private static AvatarMesh buildTorusXY(float rx, float ry, float tubeR, int segsU, int segsV) {
        int verts = (segsU + 1) * (segsV + 1);
        float[] pos = new float[verts * 3];
        float[] norm = new float[verts * 3];
        float[] fur = new float[verts];
        short[] idx = new short[segsU * segsV * 6];
        int p = 0, fi = 0;
        for (int i = 0; i <= segsU; i++) {
            double u = 2.0 * Math.PI * i / segsU;
            float cu = (float) Math.cos(u);
            float su = (float) Math.sin(u);
            float cx = rx * cu;
            float cy = ry * su;
            for (int j = 0; j <= segsV; j++) {
                double v = 2.0 * Math.PI * j / segsV;
                float cv = (float) Math.cos(v);
                float sv = (float) Math.sin(v);
                float nx = cu * cv;
                float ny = su * cv;
                float nz = sv;
                pos[p] = cx + tubeR * nx;
                pos[p + 1] = cy + tubeR * ny;
                pos[p + 2] = tubeR * nz;
                norm[p] = nx; norm[p + 1] = ny; norm[p + 2] = nz;
                fur[fi++] = 0f;
                p += 3;
            }
        }
        fillGridIndices(idx, segsU, segsV, true);
        return new AvatarMesh(pos, norm, fur, idx);
    }

    private static AvatarMesh buildSmileArc(float halfWidth, float tubeR, float curveY, float curveZ, int segsU, int segsV) {
        int verts = (segsU + 1) * (segsV + 1);
        float[] pos = new float[verts * 3];
        float[] norm = new float[verts * 3];
        float[] fur = new float[verts];
        short[] idx = new short[segsU * segsV * 6];
        int p = 0, fi = 0;
        for (int i = 0; i <= segsU; i++) {
            float t = -1f + 2f * i / segsU;
            float x = t * halfWidth;
            float y = curveY * (1f - t * t);
            float z = curveZ * (1f - t * t);
            float r = tubeR * (float) Math.sqrt(Math.max(0.28f, 1f - 0.65f * t * t));
            for (int j = 0; j <= segsV; j++) {
                double v = 2.0 * Math.PI * j / segsV;
                float cv = (float) Math.cos(v);
                float sv = (float) Math.sin(v);
                pos[p] = x;
                pos[p + 1] = y + r * cv;
                pos[p + 2] = z + r * sv;
                norm[p] = t * 0.2f;
                norm[p + 1] = cv;
                norm[p + 2] = sv;
                fur[fi++] = 0f;
                p += 3;
            }
        }
        fillGridIndices(idx, segsU, segsV, true);
        return new AvatarMesh(pos, norm, fur, idx);
    }

    private static void computeGridNormals(float[] pos, float[] norm, int stacks, int slices, boolean outwardByPos) {
        int stride = slices + 1;
        for (int i = 0; i <= stacks; i++) {
            int im = Math.max(0, i - 1);
            int ip = Math.min(stacks, i + 1);
            for (int j = 0; j <= slices; j++) {
                int jm = (j == 0) ? (slices - 1) : (j - 1);
                int jp = (j == slices) ? 1 : (j + 1);

                int idxUp = (ip * stride + j) * 3;
                int idxDn = (im * stride + j) * 3;
                int idxRt = (i * stride + jp) * 3;
                int idxLt = (i * stride + jm) * 3;
                int dst = (i * stride + j) * 3;

                float dux = pos[idxUp] - pos[idxDn];
                float duy = pos[idxUp + 1] - pos[idxDn + 1];
                float duz = pos[idxUp + 2] - pos[idxDn + 2];

                float dvx = pos[idxRt] - pos[idxLt];
                float dvy = pos[idxRt + 1] - pos[idxLt + 1];
                float dvz = pos[idxRt + 2] - pos[idxLt + 2];

                float nx = dvy * duz - dvz * duy;
                float ny = dvz * dux - dvx * duz;
                float nz = dvx * duy - dvy * dux;
                float nl = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
                if (nl < 1e-5f) {
                    norm[dst] = 0f; norm[dst + 1] = (i > stacks / 2) ? 1f : -1f; norm[dst + 2] = 0f;
                } else {
                    float sgn = 1f;
                    if (outwardByPos) {
                        float dot = nx * pos[dst] + ny * pos[dst + 1] + nz * pos[dst + 2];
                        if (dot < 0f) sgn = -1f;
                    }
                    norm[dst] = sgn * nx / nl;
                    norm[dst + 1] = sgn * ny / nl;
                    norm[dst + 2] = sgn * nz / nl;
                }
            }
        }
    }

    private static void fillGridIndices(short[] idx, int stacks, int slices, boolean flipWinding) {
        int k = 0;
        for (int i = 0; i < stacks; i++) {
            for (int j = 0; j < slices; j++) {
                int a = i * (slices + 1) + j;
                int b = a + slices + 1;
                if (flipWinding) {
                    idx[k++] = (short) a;
                    idx[k++] = (short) b;
                    idx[k++] = (short) (a + 1);
                    idx[k++] = (short) (a + 1);
                    idx[k++] = (short) b;
                    idx[k++] = (short) (b + 1);
                } else {
                    idx[k++] = (short) a;
                    idx[k++] = (short) (a + 1);
                    idx[k++] = (short) b;
                    idx[k++] = (short) (a + 1);
                    idx[k++] = (short) (b + 1);
                    idx[k++] = (short) b;
                }
            }
        }
    }

    // =========================================================================
    // Dedicated 60 fps EGL14 + GLES20 Render Thread with Spring Physics & Fur
    // =========================================================================

    /** Tileable two-octave value noise (smoothstep interpolation), as luminance bytes. */
    private static ByteBuffer buildFurNoiseTexels() {
        Random r = new Random(1234);
        int c1 = FUR_TEX_CELLS, c2 = FUR_TEX_CELLS * 2;
        float[] g1 = new float[c1 * c1];
        float[] g2 = new float[c2 * c2];
        for (int i = 0; i < g1.length; i++) g1[i] = r.nextFloat();
        for (int i = 0; i < g2.length; i++) g2[i] = r.nextFloat();
        ByteBuffer buf = ByteBuffer.allocateDirect(FUR_TEX_SIZE * FUR_TEX_SIZE);
        for (int y = 0; y < FUR_TEX_SIZE; y++) {
            for (int x = 0; x < FUR_TEX_SIZE; x++) {
                float u = (x + 0.5f) / FUR_TEX_SIZE, v = (y + 0.5f) / FUR_TEX_SIZE;
                // Mostly fine strands with a little clumping, so the coat reads as fuzz, not blotches.
                float n = periodicValueNoise(g1, c1, u * c1, v * c1) * 0.38f
                        + periodicValueNoise(g2, c2, u * c2, v * c2) * 0.62f;
                n = 0.5f + (n - 0.5f) * 1.35f;
                buf.put((byte) Math.round(Math.max(0f, Math.min(1f, n)) * 255f));
            }
        }
        buf.position(0);
        return buf;
    }

    private static float periodicValueNoise(float[] g, int cells, float x, float y) {
        int ix = (int) Math.floor(x), iy = (int) Math.floor(y);
        float fx = x - ix, fy = y - iy;
        fx = fx * fx * (3f - 2f * fx);
        fy = fy * fy * (3f - 2f * fy);
        int x0 = Math.floorMod(ix, cells), x1 = (x0 + 1) % cells;
        int y0 = Math.floorMod(iy, cells), y1 = (y0 + 1) % cells;
        float a = g[y0 * cells + x0], b = g[y0 * cells + x1];
        float c = g[y1 * cells + x0], d = g[y1 * cells + x1];
        float top = a + (b - a) * fx, bot = c + (d - c) * fx;
        return top + (bot - top) * fy;
    }

    private final class RenderThread extends AvatarRenderThread {
        // Measured on the R1 (427x313 hero, frame incl. glFinish): 7 shells + 4x MSAA +
        // procedural noise = 74 ms; 5 shells, no MSAA, texture noise, mediump = ~23 ms.
        // MSAA nearly tripled the cost of every blended shell; edge AA covers the face.
        // Full-screen idle hero (458x545): 5 shells = ~34 ms; culling the body shells' back
        // faces brought that to ~24.5 ms, which pays for 8 shells. Check with log tag R1Avatar.
        private static final int FUR_SHELLS = 8;
        /** The body mesh's outward faces; the other side is culled on fur shells. */
        private static final int BODY_SHELL_CULL = GLES20.GL_BACK;

        private int program;
        private int uMVP, uModel, uCamPos, uBaseColor, uRimColor, uEmissive, uBgColor;
        private int uShininess, uSpecStrength, uRimStrength, uRimPower, uMatMode;
        private int uShellLayer, uFurLen, uBottomFade, uLaptopGlow, uAlpha;
        private int uEdgeAA = -1;
        private boolean edgeAaSupported = false;

        private void setEdgeAA(boolean on) {
            if (edgeAaSupported && uEdgeAA >= 0) GLES20.glUniform1f(uEdgeAA, on ? 1f : 0f);
        }
        private int aPos, aNorm, aFur;

        // Core Muse Charm plush meshes
        private AvatarMesh bodyMesh;
        private AvatarMesh facePadMesh;
        private AvatarMesh leftArmMesh;
        private AvatarMesh rightWaveArmMesh;
        private AvatarMesh rightRestArmMesh;
        private AvatarMesh thumbNubMesh;
        private AvatarMesh eyeMesh;
        private AvatarMesh smileMesh;
        private AvatarMesh mouthOpenMesh;
        private AvatarMesh sphereMesh;
        private AvatarMesh haloMesh;

        // Contextual 3D Prop meshes
        private AvatarMesh headbandMesh;
        private AvatarMesh earCupMesh;
        private AvatarMesh boxMesh;
        private AvatarMesh slabMesh;
        private AvatarMesh umbrellaCanopyMesh;

        private final float[] projMat = new float[16];
        private final float[] viewMat = new float[16];
        private final float[] vpMat = new float[16];
        private final float[] rootMat = new float[16];
        private final float[] partMat = new float[16];
        private final float[] mvpMat = new float[16];

        // Spring physics & animation state
        private final Random rng = new Random(77);
        private float time = 0f;
        private float tiltX = 0f, tiltY = 0f;
        private float spinYaw = 0f;
        private float spinVel = 0f;
        private float squashY = 0f;
        private float squashVel = 0f;
        private float hopY = 0f;
        private float hopVel = 0f;

        private float gazeX = 0f, gazeY = 0f, targetGazeX = 0f, targetGazeY = 0f;
        private float nextGazeChange = 2.4f;
        private float blinkAmt = 0f, nextBlinkTime = 2.8f;
        private boolean doubleBlinkPending = false;

        private float happyPulse = 0f;
        // Right arm rests at his side and rises to wave only on hello, a tap/pet, or a prop.
        private float waveBlend = 1f;
        private float waveHold = 2.6f;
        private float jumpFlip = 0f;
        private float flipTumble = 0f;
        private float dizzyPulse = 0f;
        private float chargePulse = 0f;
        private float sparkleBurst = 0f;

        private float listenBlend = 0f, thinkBlend = 0f, speakBlend = 0f, offlineBlend = 0f;
        private float laptopBlend = 0f, umbrellaBlend = 0f, noteBlend = 0f;
        private float listenEnergy = 0f, speechEnergy = 0f;
        private float mouthOpen = 0f, mouthWide = 0.5f;
        private float nodPhase = 0f, nodAmp = 0f;

        RenderThread(SurfaceTexture st, int w, int h, boolean startPaused) {
            super("r1-muse-charm-gl", st, w, h, startPaused, false);
        }

        @Override
        protected boolean isActive() {
            return !"idle".equals(state) || fingerDragging;
        }

        @Override
        protected void onIdleBlinkWake() {
            nextBlinkTime = time;
        }

        @Override
        protected void initGl() {
            int vs = compileShader(GLES20.GL_VERTEX_SHADER, VERT_SHADER);
            String exts = GLES20.glGetString(GLES20.GL_EXTENSIONS);
            edgeAaSupported = exts != null && exts.contains("GL_OES_standard_derivatives");
            String frag = FRAG_SHADER;
            if (edgeAaSupported) {
                // Analytic silhouette anti-aliasing for the small face features.
                frag = "#extension GL_OES_standard_derivatives : enable\n" + frag.replace(EDGE_AA_MARKER, EDGE_AA_LINE);
            }
            int fs = compileShader(GLES20.GL_FRAGMENT_SHADER, frag);
            program = GLES20.glCreateProgram();
            GLES20.glAttachShader(program, vs);
            GLES20.glAttachShader(program, fs);
            GLES20.glLinkProgram(program);
            int[] linked = new int[1];
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0);
            if (linked[0] == 0) Log.e(TAG, "Program link error: " + GLES20.glGetProgramInfoLog(program));

            uMVP          = GLES20.glGetUniformLocation(program, "uMVP");
            uModel        = GLES20.glGetUniformLocation(program, "uModel");
            uCamPos       = GLES20.glGetUniformLocation(program, "uCamPos");
            uBaseColor    = GLES20.glGetUniformLocation(program, "uBaseColor");
            uRimColor     = GLES20.glGetUniformLocation(program, "uRimColor");
            uEmissive     = GLES20.glGetUniformLocation(program, "uEmissive");
            uBgColor      = GLES20.glGetUniformLocation(program, "uBgColor");
            uShininess    = GLES20.glGetUniformLocation(program, "uShininess");
            uSpecStrength = GLES20.glGetUniformLocation(program, "uSpecStrength");
            uRimStrength  = GLES20.glGetUniformLocation(program, "uRimStrength");
            uRimPower     = GLES20.glGetUniformLocation(program, "uRimPower");
            uMatMode      = GLES20.glGetUniformLocation(program, "uMatMode");
            uShellLayer   = GLES20.glGetUniformLocation(program, "uShellLayer");
            uEdgeAA       = GLES20.glGetUniformLocation(program, "uEdgeAA");
            uFurLen       = GLES20.glGetUniformLocation(program, "uFurLen");
            uBottomFade   = GLES20.glGetUniformLocation(program, "uBottomFade");
            uLaptopGlow   = GLES20.glGetUniformLocation(program, "uLaptopGlow");
            uAlpha        = GLES20.glGetUniformLocation(program, "uAlpha");
            aPos          = GLES20.glGetAttribLocation(program, "aPos");
            aNorm         = GLES20.glGetAttribLocation(program, "aNorm");
            aFur          = GLES20.glGetAttribLocation(program, "aFur");

            // Core plush character meshes (sculpted to Muse Charm proportions!)
            bodyMesh         = buildPlushBody(46, 56);
            facePadMesh      = buildFacePad(26, 32);
            leftArmMesh      = buildCurvedPlushArm(false, 16, 18);
            rightWaveArmMesh = buildCurvedPlushArm(true, 18, 20);
            rightRestArmMesh = buildCurvedPlushArm(false, 16, 18, true);
            thumbNubMesh     = buildSuperEllipsoid(0.068f, 0.096f, 0.064f, 0.85f, 0.85f, 12, 16, 1.0f);
            eyeMesh          = buildSuperEllipsoid(0.050f, 0.053f, 0.041f, 0.96f, 0.96f, 14, 18, 0f);
            smileMesh        = buildSmileArc(0.054f, 0.0098f, -0.022f, 0.014f, 18, 8);
            mouthOpenMesh    = buildSuperEllipsoid(0.058f, 0.046f, 0.024f, 0.85f, 0.85f, 12, 16, 0f);
            sphereMesh       = buildSuperEllipsoid(1f, 1f, 1f, 1f, 1f, 12, 16, 0f);
            haloMesh         = buildTorusXY(1.05f, 1.05f, 0.018f, 44, 10);

            // Contextual 3D Prop meshes
            headbandMesh       = buildHeadbandArch(0.555f, 0.565f, 0.046f, 0.088f, 28, 12);
            earCupMesh         = buildSuperEllipsoid(0.085f, 0.175f, 0.155f, 0.65f, 0.72f, 14, 18, 0f);
            boxMesh            = buildRoundedBox(1f, 1f, 1f);
            slabMesh           = buildFlatSlabMesh();
            umbrellaCanopyMesh = buildUmbrellaCanopy(0.96f, 0.44f, 12, 8);

            uploadFurTexture();

            GLES20.glEnable(GLES20.GL_DEPTH_TEST);
            GLES20.glDepthFunc(GLES20.GL_LEQUAL);
            GLES20.glEnable(GLES20.GL_BLEND);
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        }

        private void uploadFurTexture() {
            int[] tex = new int[1];
            GLES20.glGenTextures(1, tex, 0);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[0]);
            GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, FUR_TEX_SIZE, FUR_TEX_SIZE, 0,
                    GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, buildFurNoiseTexels());
            GLES20.glGenerateMipmap(GLES20.GL_TEXTURE_2D);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR_MIPMAP_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_REPEAT);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_REPEAT);
            GLES20.glUseProgram(program);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uFurTex"), 0);
        }

        @Override
        protected void updateProjection(int w, int h) {
            GLES20.glViewport(0, 0, w, h);
            float aspect = (float) w / (float) Math.max(1, h);
            float fov = aspect > 1.15f ? 30f : 32f;
            Matrix.perspectiveM(projMat, 0, fov, aspect, 0.5f, 25f);
            // Frame intimately from crown to soft fading lower torso like the Muse Charm screen
            camZ = aspect > 1.15f ? 3.85f : 4.20f;
            camLift = -1f; // new projection: always rebuild the view-projection matrix
            applyCamera();
        }

        private float camZ = 4.20f;
        private float camLift = -1f;

        /** Looks a little down onto the desk while working, like a 3/4 desk shot. */
        private void applyCamera() {
            float lift = laptopBlend * CAM_LIFT;
            if (Math.abs(lift - camLift) < 0.002f) return;
            camLift = lift;
            Matrix.setLookAtM(viewMat, 0,
                    0f, 0.12f + lift, camZ,
                    0f, 0.02f - laptopBlend * 0.10f, 0f,
                    0f, 1f, 0f);
            Matrix.multiplyMM(vpMat, 0, projMat, 0, viewMat, 0);
        }

        private float lerp(float a, float b, float t) {
            return a + (b - a) * Math.min(1f, Math.max(0f, t));
        }

        @Override
        protected void stepFrame(float dt) {
            time += dt;
            String st = state;
            boolean isListening = "listening".equals(st);
            boolean isThinking  = "thinking".equals(st);
            boolean isSpeaking  = "speaking".equals(st);

            listenBlend  = lerp(listenBlend,  isListening ? 1f : 0f, dt * 7f);
            thinkBlend   = lerp(thinkBlend,   isThinking  ? 1f : 0f, dt * 6f);
            speakBlend   = lerp(speakBlend,   isSpeaking  ? 1f : 0f, dt * 8f);
            offlineBlend = lerp(offlineBlend, offline     ? 1f : 0f, dt * 4f);

            // Resolve active contextual 3D prop blend
            int activeProp = forcedProp;
            if (activeProp == PROP_NONE && autoThinkLaptop && isThinking) {
                activeProp = PROP_LAPTOP;
            }
            laptopBlend   = lerp(laptopBlend,   activeProp == PROP_LAPTOP    ? 1f : 0f, dt * 5.5f);
            umbrellaBlend = lerp(umbrellaBlend, activeProp == PROP_UMBRELLA  ? 1f : 0f, dt * 5.5f);
            noteBlend     = lerp(noteBlend,     activeProp == PROP_NOTETAKER ? 1f : 0f, dt * 5.5f);

            tiltX = lerp(tiltX, tiltTargetX, dt * 7f);
            tiltY = lerp(tiltY, tiltTargetY, dt * 7f);

            // Interactive touch spin
            float imp = touchSpinImpulse;
            if (Math.abs(imp) > 0.01f) {
                touchSpinImpulse = 0f;
                spinYaw += imp;
                spinVel = imp / Math.max(0.012f, dt) * 0.12f;
            }
            if (!fingerDragging) {
                float normYaw = ((spinYaw + 180f) % 360f + 360f) % 360f - 180f;
                spinYaw = normYaw;
                float springForce = -spinYaw * 14f - spinVel * 4.5f;
                spinVel += springForce * dt;
                spinYaw += spinVel * dt;
            }

            if (pokeTrigger > 0.5f) {
                pokeTrigger = 0f;
                happyPulse = 1f;
                sparkleBurst = 1f;
                squashVel = -3.2f;
                hopVel = 1.4f;
            }
            if (jumpFlipTrigger > 0.5f) {
                jumpFlipTrigger = 0f;
                jumpFlip = 1f;
                happyPulse = 1f;
                sparkleBurst = 1f;
                squashVel = 2.5f;
                hopVel = 2.6f;
            }
            if (dizzyTrigger > 0.5f) {
                dizzyTrigger = 0f;
                dizzyPulse = 1f;
            }
            if (flipTumbleTrigger > 0.5f) {
                flipTumbleTrigger = 0f;
                flipTumble = 1f;
                sparkleBurst = 1f;
            }
            if (chargeTrigger > 0.5f) {
                chargeTrigger = 0f;
                chargePulse = 1f;
                sparkleBurst = 1f;
                hopVel = 1.9f;
            }

            // Damped harmonic squash-and-stretch spring
            float sqAccel = -140f * squashY - 10.5f * squashVel;
            squashVel += sqAccel * dt;
            squashY += squashVel * dt;
            squashY = Math.max(-0.26f, Math.min(0.26f, squashY));

            if (hopY > 0f || hopVel > 0f) {
                hopVel -= 9.5f * dt;
                hopY += hopVel * dt;
                if (hopY < 0f) {
                    hopY = 0f;
                    if (hopVel < -0.7f) squashVel = hopVel * 1.12f;
                    hopVel = 0f;
                }
            }

            if (happyPulse > 0.6f) waveHold = Math.max(waveHold, 1.6f);
            if (laptopBlend > 0.1f) waveHold = 0f; // both paws stay on the keys while working
            waveHold = Math.max(0f, waveHold - dt);
            // The laptop pose types with the resting arm; notepad and umbrella hold the raised one.
            boolean propArm = activeProp == PROP_NOTETAKER || activeProp == PROP_UMBRELLA
                    || noteBlend > 0.02f || umbrellaBlend > 0.02f;
            waveBlend = lerp(waveBlend, (waveHold > 0f || propArm) ? 1f : 0f, dt * 6f);

            happyPulse   = Math.max(0f, happyPulse   - dt * 1.10f);
            sparkleBurst = Math.max(0f, sparkleBurst - dt * 0.95f);
            jumpFlip     = Math.max(0f, jumpFlip     - dt * 1.15f);
            flipTumble   = Math.max(0f, flipTumble   - dt * 1.10f);
            dizzyPulse   = Math.max(0f, dizzyPulse   - dt * 0.60f);
            chargePulse  = Math.max(0f, chargePulse  - dt * 0.72f);

            if (!isSpeaking && !"neutral".equals(emotion) && emotionSetAtMs > 0L
                    && (System.currentTimeMillis() - emotionSetAtMs) > 9000L) {
                emotion = "neutral";
            }

            listenEnergy = lerp(listenEnergy, micEnergyTarget, dt * 14f);
            micEnergyTarget *= (float) Math.pow(0.08, dt);

            long sinceVis = System.currentTimeMillis() - lastVisemeMs;
            float tOpen = 0f, tWide = 0.5f, tRms = 0f;
            if (isSpeaking) {
                if (sinceVis < 260L) {
                    tOpen = speechOpenTarget;
                    tWide = speechWideTarget;
                    tRms  = speechRmsTarget;
                } else {
                    tOpen = 0.05f;
                    tRms  = 0.06f;
                }
                if (speechEmphasisTarget > 0.25f) {
                    nodAmp = Math.min(1f, Math.max(nodAmp, speechEmphasisTarget));
                    speechEmphasisTarget *= 0.6f;
                }
            } else {
                speechEmphasisTarget = 0f;
            }
            mouthOpen = lerp(mouthOpen, tOpen, dt * (tOpen > mouthOpen ? 24f : 14f));
            mouthWide = lerp(mouthWide, tWide, dt * 15f);
            speechEnergy = lerp(speechEnergy, tRms, dt * 14f);
            nodPhase += dt * (4.5f + speechEnergy * 3.5f);
            nodAmp = Math.max(0f, nodAmp - dt * 2.0f);

            // Natural blinking
            if (time >= nextBlinkTime) {
                blinkAmt = 1f;
                if (doubleBlinkPending) {
                    doubleBlinkPending = false;
                    nextBlinkTime = time + 2.6f + rng.nextFloat() * 3.2f;
                } else if (rng.nextFloat() < 0.22f) {
                    doubleBlinkPending = true;
                    nextBlinkTime = time + 0.20f;
                } else {
                    nextBlinkTime = time + 2.6f + rng.nextFloat() * 3.4f;
                }
            }
            if (blinkAmt > 0f) blinkAmt = Math.max(0f, blinkAmt - dt * 7.8f);

            // Gentle curious eye glances (mostly looking warmly at the user, or down at laptop when working!)
            if (time >= nextGazeChange) {
                nextGazeChange = time + 2.2f + rng.nextFloat() * 2.8f;
                if (rng.nextFloat() < 0.65f) {
                    targetGazeX = 0f; targetGazeY = 0f;
                } else {
                    targetGazeX = (rng.nextFloat() - 0.5f) * 0.55f;
                    targetGazeY = (rng.nextFloat() - 0.5f) * 0.30f;
                }
            }
            float wantGX = isListening ? 0f
                    : (laptopBlend > 0.5f ? 0.25f : (targetGazeX + tiltX * 0.25f));
            float wantGY = laptopBlend > 0.5f ? -0.35f : (targetGazeY - tiltY * 0.18f);
            gazeX = lerp(gazeX, wantGX, dt * 9f);
            gazeY = lerp(gazeY, wantGY, dt * 9f);
        }

        private void drawMeshEx(
                AvatarMesh mesh, float[] modelMat,
                float br, float bg, float bb,
                float rr, float rg, float rb,
                float er, float eg, float eb,
                float shininess, float specStrength, float rimStrength, float rimPower,
                float matMode, float shellLayer, float furLen, float bottomFade, float laptopGlow, float alpha) {
            Matrix.multiplyMM(mvpMat, 0, vpMat, 0, modelMat, 0);
            GLES20.glUniformMatrix4fv(uMVP, 1, false, mvpMat, 0);
            GLES20.glUniformMatrix4fv(uModel, 1, false, modelMat, 0);
            GLES20.glUniform3f(uBaseColor, br, bg, bb);
            GLES20.glUniform3f(uRimColor, rr, rg, rb);
            GLES20.glUniform3f(uEmissive, er, eg, eb);
            GLES20.glUniform1f(uShininess, shininess);
            GLES20.glUniform1f(uSpecStrength, specStrength);
            GLES20.glUniform1f(uRimStrength, rimStrength);
            GLES20.glUniform1f(uRimPower, rimPower);
            GLES20.glUniform1f(uMatMode, matMode);
            GLES20.glUniform1f(uShellLayer, shellLayer);
            GLES20.glUniform1f(uFurLen, furLen);
            GLES20.glUniform1f(uBottomFade, bottomFade);
            GLES20.glUniform1f(uLaptopGlow, laptopGlow);
            GLES20.glUniform1f(uAlpha, alpha);

            GLES20.glEnableVertexAttribArray(aPos);
            GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, mesh.posBuf);
            GLES20.glEnableVertexAttribArray(aNorm);
            GLES20.glVertexAttribPointer(aNorm, 3, GLES20.GL_FLOAT, false, 0, mesh.normBuf);
            GLES20.glEnableVertexAttribArray(aFur);
            GLES20.glVertexAttribPointer(aFur, 1, GLES20.GL_FLOAT, false, 0, mesh.furBuf);
            GLES20.glDrawElements(GLES20.GL_TRIANGLES, mesh.indexCount, GLES20.GL_UNSIGNED_SHORT, mesh.idxBuf);
        }

        /**
         * Renders a plush furry mesh: opaque velvet base coat followed by concentric extruded fur shells!
         */
        private void drawPlushFurMesh(
                AvatarMesh mesh, float[] modelMat,
                float br, float bg, float bb,
                float rr, float rg, float rb,
                float bottomFade, float laptopGlow) {
            // 1. Opaque undercoat (depth write ON)
            GLES20.glDepthMask(true);
            drawMeshEx(mesh, modelMat,
                    br, bg, bb, rr, rg, rb, 0f, 0f, 0f,
                    10f, 0.02f, 0.24f, 2.6f,
                    1.0f, 0.0f, 0.0f, bottomFade, laptopGlow, 1.0f);

            // 2. Concentric translucent velvet micro-fur shells (depth write OFF -> soft fuzzy silhouette!)
            GLES20.glDepthMask(false);
            final float maxFurLen = 0.036f;
            for (int s = 1; s <= FUR_SHELLS; s++) {
                float layer = (float) s / FUR_SHELLS;
                drawMeshEx(mesh, modelMat,
                        br, bg, bb, rr, rg, rb, 0f, 0f, 0f,
                        10f, 0.01f, 0.28f, 2.2f,
                        1.0f, layer, maxFurLen, bottomFade, laptopGlow, 1.0f);
            }
            GLES20.glDepthMask(true);
        }

        @Override
        protected void drawFrame() {
            GLES20.glClearColor(bgR, bgG, bgB, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);
            GLES20.glUseProgram(program);
            applyCamera();
            GLES20.glUniform3f(uCamPos, 0f, 0.12f + camLift, camZ - 0.1f);
            GLES20.glUniform3f(uBgColor, bgR, bgG, bgB);

            int idx = getActiveOutfitIndex();
            float[] fleece = FLEECE_COLORS[idx];
            float[] acc = ACCENT_COLORS[idx];

            float accR = (themeAccR >= 0f) ? themeAccR : acc[0];
            float accG = (themeAccG >= 0f) ? themeAccG : acc[1];
            float accB = (themeAccB >= 0f) ? themeAccB : acc[2];
            accR = lerp(accR, 0.96f, listenBlend);
            accG = lerp(accG, 0.40f, listenBlend);
            accB = lerp(accB, 0.34f, listenBlend);
            if (chargePulse > 0.02f) {
                accR = lerp(accR, 0.38f, chargePulse * 0.8f);
                accG = lerp(accG, 0.95f, chargePulse * 0.8f);
                accB = lerp(accB, 0.62f, chargePulse * 0.8f);
            }

            // Cozy breathing + squash-and-stretch + interactive hop/flips
            float breath = (float) Math.sin(time * (lowBattery ? 1.4f : 2.1f));
            float breathScaleY = 1.0f + breath * 0.018f + squashY + speechEnergy * 0.028f;
            float breathScaleXZ = 1.0f / (float) Math.sqrt(Math.max(0.65f, breathScaleY));

            float flipDeg = 0f;
            if (flipTumble > 0.005f) {
                float p = 1f - flipTumble;
                flipDeg = (1f - (1f - p) * (1f - p)) * 360f;
            }
            float twirlDeg = 0f;
            if (jumpFlip > 0.005f) {
                float p = 1f - jumpFlip;
                twirlDeg = (1f - (1f - p) * (1f - p)) * 360f;
            }

            // Signature charming slight head tilt (~3.5° like the Muse Charm hero photo!)
            // When laptop prop is active, angle ~18° to the right facing the laptop like Image 4!
            float baseTiltRoll = 3.2f * (1f - laptopBlend) + (float) Math.sin(time * 1.05f) * 1.8f;
            float wobbleRoll   = baseTiltRoll - tiltX * 8f;
            float wobbleYaw    = tiltX * 13f + spinYaw + twirlDeg + laptopBlend * 38f
                    + (float) Math.sin(time * 0.65f) * 3.0f;
            float wobblePitch  = -tiltY * 7f + listenBlend * 5f + laptopBlend * 6f
                    + (float) Math.sin(nodPhase) * (speakBlend * 3.5f + nodAmp * 5.5f);
            if (dizzyPulse > 0.02f) {
                wobbleRoll += (float) Math.sin(dizzyPulse * 18f) * 24f * dizzyPulse;
                wobbleYaw  += (float) Math.cos(dizzyPulse * 14f) * 20f * dizzyPulse;
            }

            // Shift subtly down when umbrella is overhead so umbrella + Muse fit gracefully in frame
            float rootShiftX = tiltX * 0.06f + laptopBlend * BODY_LAPTOP_X;
            float rootShiftY = -0.08f + breath * 0.025f + hopY - umbrellaBlend * 0.26f;
            float rootScale  = 1.0f - umbrellaBlend * 0.16f - laptopBlend * 0.08f;

            Matrix.setIdentityM(rootMat, 0);
            Matrix.translateM(rootMat, 0, rootShiftX, rootShiftY, listenBlend * 0.14f);
            Matrix.scaleM(rootMat, 0, rootScale, rootScale, rootScale);
            Matrix.rotateM(rootMat, 0, wobbleYaw, 0f, 1f, 0f);
            Matrix.rotateM(rootMat, 0, wobblePitch, 1f, 0f, 0f);
            Matrix.rotateM(rootMat, 0, wobbleRoll + flipDeg, 0f, 0f, 1f);
            Matrix.scaleM(rootMat, 0, breathScaleXZ, breathScaleY, breathScaleXZ);

            // Bottom vignette fade (strong in resting Muse Charm pose, fades cleanly off when jumping!)
            float bottomFade = Math.max(0f, 1f - hopY * 1.8f) * (1f - flipTumble);
            float lapGlow = laptopBlend;

            // =================================================================
            // 1. OPAQUE FACE + EYES + MOUTH FIRST? No: Draw opaque body base,
            //    opaque face, eyes, mouth, arms base, props, THEN fur shells last
            //    so translucent fur hairs softly overlap edges cleanly!
            // =================================================================
            float rimR = 1.00f, rimG = 0.94f, rimB = 0.84f;

            // 1a. Continuous plush hooded onesie body with per-pixel analytical squircle face!
            boolean isHappyEmo = "happy".equals(emotion) || "amused".equals(emotion) || happyPulse > 0.25f;
            float blushBoost = happyPulse * 0.80f + (isHappyEmo ? 0.28f : 0f);
            GLES20.glDepthMask(true);
            setEdgeAA(true);
            drawMeshEx(bodyMesh, rootMat,
                    fleece[0], fleece[1], fleece[2],
                    rimR, rimG, rimB, 0f, 0f, 0f,
                    10f, 0.02f, 0.24f, 2.6f,
                    2.0f + blushBoost, 0.0f, 0.0f, bottomFade, lapGlow, 1.0f);
            setEdgeAA(false);

            // 1c. Wide-set glossy jet-black bead eyes + crisp upper-right Muse Charm catchlight
            float blinkClose = (float) Math.sin(blinkAmt * Math.PI);
            float eyeSquishY = Math.max(0.14f, 1.0f - blinkClose * 0.88f - (isHappyEmo ? 0.22f : 0f));
            float eyeScale = 1.0f + listenBlend * 0.10f - offlineBlend * 0.08f;

            setEdgeAA(true);
            for (int side = -1; side <= 1; side += 2) {
                float ex = side * 0.162f + gazeX * 0.024f;
                float ey = 0.484f + gazeY * 0.016f;
                // Place flush onto the gently recessed continuous face surface!
                float ez = 0.448f - ex * ex * 0.58f;

                Matrix.setIdentityM(partMat, 0);
                Matrix.multiplyMM(partMat, 0, rootMat, 0, partMat, 0);
                Matrix.translateM(partMat, 0, ex, ey, ez);
                Matrix.scaleM(partMat, 0, eyeScale, eyeScale * eyeSquishY, 1f);
                drawMeshEx(eyeMesh, partMat,
                        0.022f, 0.020f, 0.022f,
                        0.28f, 0.26f, 0.30f, 0f, 0f, 0f,
                        180f, 0.85f, 0.12f, 3.2f,
                        0f, 0f, 0f, 0f, lapGlow * 0.5f, 1.0f);

                // Crisp upper-right catchlight matching ref_face.png (1:30 o'clock!)
                if (blinkClose < 0.5f && offlineBlend < 0.7f && noteBlend < 0.5f) {
                    Matrix.setIdentityM(partMat, 0);
                    Matrix.multiplyMM(partMat, 0, rootMat, 0, partMat, 0);
                    Matrix.translateM(partMat, 0, ex + 0.015f, ey + 0.016f * eyeSquishY, ez + 0.033f);
                    Matrix.scaleM(partMat, 0, 0.0132f, 0.0132f * Math.max(0.55f, eyeSquishY), 0.008f);
                    drawMeshEx(sphereMesh, partMat,
                            1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f,
                            16f, 0f, 0f, 2f, 0f, 0f, 0f, 0f, 0f, 0.97f);

                    // Ultra-subtle pinpoint secondary glint right below-right
                    Matrix.setIdentityM(partMat, 0);
                    Matrix.multiplyMM(partMat, 0, rootMat, 0, partMat, 0);
                    Matrix.translateM(partMat, 0, ex + 0.023f, ey - 0.002f * eyeSquishY, ez + 0.031f);
                    Matrix.scaleM(partMat, 0, 0.0046f, 0.0046f, 0.004f);
                    drawMeshEx(sphereMesh, partMat,
                            1f, 1f, 1f, 1f, 1f, 1f, 0.92f, 0.95f, 1f,
                            16f, 0f, 0f, 2f, 0f, 0f, 0f, 0f, 0f, 0.65f);
                }
            }

            // 1d. Dainty warm-charcoal U-smile / 40 Hz live talking mouth
            if (mouthOpen > 0.08f) {
                Matrix.setIdentityM(partMat, 0);
                Matrix.multiplyMM(partMat, 0, rootMat, 0, partMat, 0);
                Matrix.translateM(partMat, 0, 0f, 0.435f - mouthOpen * 0.012f, 0.464f);
                Matrix.scaleM(partMat, 0, 0.68f + mouthWide * 0.56f, 0.34f + mouthOpen * 1.05f, 0.8f);
                drawMeshEx(mouthOpenMesh, partMat,
                        0.32f, 0.14f, 0.15f,
                        0.70f, 0.35f, 0.34f,
                        0.12f, 0.04f, 0.05f,
                        20f, 0.12f, 0.08f, 2f, 0f, 0f, 0f, 0f, 0f, 1.0f);
            } else {
                Matrix.setIdentityM(partMat, 0);
                Matrix.multiplyMM(partMat, 0, rootMat, 0, partMat, 0);
                Matrix.translateM(partMat, 0, 0f, 0.443f, 0.468f);
                Matrix.scaleM(partMat, 0, 0.95f + happyPulse * 0.24f, 1.0f + happyPulse * 0.28f, 1f);
                drawMeshEx(smileMesh, partMat,
                        0.11f, 0.075f, 0.068f,
                        0.18f, 0.14f, 0.13f, 0f, 0f, 0f,
                        28f, 0.15f, 0f, 2f, 0f, 0f, 0f, 0f, 0f, 1.0f);
            }
            setEdgeAA(false);

            // =================================================================
            // 2. CURVED SEAMLESS PLUSH ARMS (LEFT RESTING + RIGHT WAVING PAW)
            // =================================================================
            float leftArmMat[] = new float[16];
            float rightArmMat[] = new float[16];
            float thumbMat[] = new float[16];

            // Compute left arm transform (flows seamlessly from shoulder into soft downward hang)
            // Working at the laptop: both paws rest on the keyboard and tap in turn. The body
            // already faces the laptop, so "forward" in body space is toward the keys. Reactions
            // (poke, charge, tilt sway) fade out while typing so the pose holds until he's done.
            float lap = laptopBlend;
            float free = 1f - lap;
            float tapL = Math.max(0f, (float) Math.sin(time * 11.0f)) * lap;
            float tapR = Math.max(0f, (float) Math.sin(time * 11.0f + 2.6f)) * lap;
            if (lap > 0.01f) {
                solveTypingArm(true, ikLeft);
                solveTypingArm(false, ikRight);
            }
            float leftRoll = free * (-tiltX * 8f + (float) Math.sin(time * 1.9f) * 2.5f
                    - happyPulse * 35f - chargePulse * 55f)
                    + lap * ikLeft[0];
            float leftPitch = lap * ikLeft[1] - tapL * TYPE_TAP - noteBlend * 48f;
            float leftYaw = 0f;

            Matrix.setIdentityM(leftArmMat, 0);
            Matrix.multiplyMM(leftArmMat, 0, rootMat, 0, leftArmMat, 0);
            Matrix.translateM(leftArmMat, 0, -0.35f, 0.12f, 0.04f);
            Matrix.rotateM(leftArmMat, 0, leftYaw, 0f, 1f, 0f);
            Matrix.rotateM(leftArmMat, 0, leftPitch, 1f, 0f, 0f);
            Matrix.rotateM(leftArmMat, 0, leftRoll, 0f, 0f, 1f);
            float reachL = 1f + lap * (ikLeft[2] - 1f);
            Matrix.scaleM(leftArmMat, 0, reachL, reachL, reachL);

            // Compute right arm transform (signature Muse Charm raised waving mitten paw!)
            float idleWave = (float) Math.sin(time * 2.4f) * 4.5f;
            float excitedWave = happyPulse * (float) Math.sin(time * 18.0f) * 18f
                    + speakBlend * (float) Math.sin(time * 5.5f) * (6f + speechEnergy * 10f);
            float rightTyping = laptopBlend * (float) Math.cos(time * 14.5f) * 5.5f;
            float rightNoteScribble = noteBlend * (float) Math.sin(time * 15.0f) * 7f;
            float rightRoll = idleWave + excitedWave - tiltX * 9f
                    - laptopBlend * 72f - noteBlend * 52f - umbrellaBlend * 12f
                    - (1f - waveBlend) * 130f; // lowered toward the swap point with the resting arm
            float rightPitch = -laptopBlend * 46f + rightTyping - noteBlend * 55f + rightNoteScribble;
            float rightYaw = -laptopBlend * 12f - noteBlend * 18f;

            Matrix.setIdentityM(rightArmMat, 0);
            Matrix.multiplyMM(rightArmMat, 0, rootMat, 0, rightArmMat, 0);
            Matrix.translateM(rightArmMat, 0, 0.40f, -0.02f, 0.05f);
            Matrix.rotateM(rightArmMat, 0, rightYaw, 0f, 1f, 0f);
            Matrix.rotateM(rightArmMat, 0, rightPitch, 1f, 0f, 0f);
            Matrix.rotateM(rightArmMat, 0, rightRoll, 0f, 0f, 1f);

            // Resting right arm: mirror of the left, lifting toward the swap point as the wave starts
            float restArmMat[] = new float[16];
            float restRoll = free * (-tiltX * 8f - (float) Math.sin(time * 1.9f + 0.7f) * 2.5f
                    + chargePulse * 55f
                    + speakBlend * (float) Math.sin(time * 5.5f) * (2f + speechEnergy * 5f))
                    + waveBlend * 106f
                    + lap * ikRight[0];
            float restPitch = lap * ikRight[1] - tapR * TYPE_TAP;
            Matrix.setIdentityM(restArmMat, 0);
            Matrix.multiplyMM(restArmMat, 0, rootMat, 0, restArmMat, 0);
            Matrix.translateM(restArmMat, 0, 0.35f, 0.12f, 0.04f);
            Matrix.rotateM(restArmMat, 0, -leftYaw, 0f, 1f, 0f);
            Matrix.rotateM(restArmMat, 0, restPitch, 1f, 0f, 0f);
            Matrix.rotateM(restArmMat, 0, restRoll, 0f, 0f, 1f);
            float reachR = 1f + lap * (ikRight[2] - 1f);
            Matrix.scaleM(restArmMat, 0, reachR, reachR, reachR);
            boolean waving = waveBlend >= 0.5f;

            // Distinct plush rounded thumb nub nested smoothly on inner-front side of waving paw (ref_hand.png!)
            Matrix.setIdentityM(thumbMat, 0);
            Matrix.multiplyMM(thumbMat, 0, rightArmMat, 0, thumbMat, 0);
            Matrix.translateM(thumbMat, 0, 0.232f, 0.365f, 0.112f);
            Matrix.rotateM(thumbMat, 0, 18f, 0f, 0f, 1f);
            Matrix.rotateM(thumbMat, 0, -12f, 1f, 0f, 0f);

            // Draw arm base coats (depth write ON)
            drawMeshEx(leftArmMesh, leftArmMat,
                    fleece[0] * 0.96f, fleece[1] * 0.96f, fleece[2] * 0.96f,
                    rimR, rimG, rimB, 0f, 0f, 0f,
                    10f, 0.02f, 0.22f, 2.6f,
                    1.0f, 0.0f, 0.0f, bottomFade, lapGlow, 1.0f);
            if (waving) {
                drawMeshEx(rightWaveArmMesh, rightArmMat,
                        fleece[0] * 0.98f, fleece[1] * 0.98f, fleece[2] * 0.98f,
                        rimR, rimG, rimB, 0f, 0f, 0f,
                        10f, 0.02f, 0.24f, 2.6f,
                        1.0f, 0.0f, 0.0f, bottomFade * 0.65f, lapGlow, 1.0f);
                drawMeshEx(thumbNubMesh, thumbMat,
                        fleece[0] * 0.99f, fleece[1] * 0.99f, fleece[2] * 0.99f,
                        rimR, rimG, rimB, 0f, 0f, 0f,
                        10f, 0.02f, 0.24f, 2.6f,
                        1.0f, 0.0f, 0.0f, bottomFade * 0.4f, lapGlow, 1.0f);
            } else {
                drawMeshEx(rightRestArmMesh, restArmMat,
                        fleece[0] * 0.96f, fleece[1] * 0.96f, fleece[2] * 0.96f,
                        rimR, rimG, rimB, 0f, 0f, 0f,
                        10f, 0.02f, 0.22f, 2.6f,
                        1.0f, 0.0f, 0.0f, bottomFade, lapGlow, 1.0f);
            }

            // =================================================================
            // 3. CONTEXTUAL 3D ACTIVITY PROPS (HEADPHONES+LAPTOP / UMBRELLA / SHADES+NOTEPAD)
            // =================================================================
            if (laptopBlend > 0.02f) {
                drawHeadphonesAndLaptop(laptopBlend);
            }
            if (umbrellaBlend > 0.02f) {
                drawRainUmbrella(umbrellaBlend);
            }
            if (noteBlend > 0.02f) {
                drawNoteTakerProps(noteBlend);
            }

            // =================================================================
            // 4. MULTI-SHELL VELVET MICRO-FUR PASS (soft fluffy surface & fuzzy backlit silhouette!)
            // =================================================================
            GLES20.glDepthMask(false);
            final float maxFurLen = 0.044f;
            for (int s = 1; s <= FUR_SHELLS; s++) {
                float layer = (float) s / FUR_SHELLS;
                GLES20.glEnable(GLES20.GL_CULL_FACE);
                GLES20.glCullFace(BODY_SHELL_CULL);
                drawMeshEx(bodyMesh, rootMat,
                        fleece[0], fleece[1], fleece[2],
                        rimR, rimG, rimB, 0f, 0f, 0f,
                        10f, 0.01f, 0.28f, 2.2f,
                        2.0f, layer, maxFurLen, bottomFade, lapGlow, 1.0f);
                GLES20.glDisable(GLES20.GL_CULL_FACE);
                drawMeshEx(leftArmMesh, leftArmMat,
                        fleece[0] * 0.96f, fleece[1] * 0.96f, fleece[2] * 0.96f,
                        rimR, rimG, rimB, 0f, 0f, 0f,
                        10f, 0.01f, 0.26f, 2.2f,
                        1.0f, layer, maxFurLen * 0.88f, bottomFade, lapGlow, 1.0f);
                if (waving) {
                    drawMeshEx(rightWaveArmMesh, rightArmMat,
                            fleece[0] * 0.98f, fleece[1] * 0.98f, fleece[2] * 0.98f,
                            rimR, rimG, rimB, 0f, 0f, 0f,
                            10f, 0.01f, 0.28f, 2.2f,
                            1.0f, layer, maxFurLen * 0.88f, bottomFade * 0.65f, lapGlow, 1.0f);
                    drawMeshEx(thumbNubMesh, thumbMat,
                            fleece[0] * 0.99f, fleece[1] * 0.99f, fleece[2] * 0.99f,
                            rimR, rimG, rimB, 0f, 0f, 0f,
                            10f, 0.01f, 0.28f, 2.2f,
                            1.0f, layer, maxFurLen * 0.72f, bottomFade * 0.4f, lapGlow, 1.0f);
                } else {
                    drawMeshEx(rightRestArmMesh, restArmMat,
                            fleece[0] * 0.96f, fleece[1] * 0.96f, fleece[2] * 0.96f,
                            rimR, rimG, rimB, 0f, 0f, 0f,
                            10f, 0.01f, 0.26f, 2.2f,
                            1.0f, layer, maxFurLen * 0.88f, bottomFade, lapGlow, 1.0f);
                }
            }
            GLES20.glDepthMask(true);

            // =================================================================
            // 5. INTERACTIVE 3D SPARKLES / DIZZY STARS / CHARGE HALO
            // =================================================================
            if (sparkleBurst > 0.02f) {
                float expand = 1f - sparkleBurst;
                for (int i = 0; i < 6; i++) {
                    float ang = i * 1.0472f + time * 2.4f;
                    float r = 0.62f + expand * 0.68f;
                    float sx = (float) Math.cos(ang) * r;
                    float sy = 0.35f + (float) Math.sin(ang * 1.5f) * 0.42f + expand * 0.48f;
                    float sz = (float) Math.sin(ang) * r * 0.50f + 0.25f;
                    float sr = 0.056f * sparkleBurst;
                    boolean coral = (i % 2 == 0);
                    Matrix.setIdentityM(partMat, 0);
                    Matrix.translateM(partMat, 0, sx, sy, sz);
                    Matrix.scaleM(partMat, 0, sr, sr, sr);
                    drawMeshEx(sphereMesh, partMat,
                            coral ? 1.0f : accR, coral ? 0.55f : accG, coral ? 0.58f : accB,
                            1f, 0.95f, 0.85f,
                            (coral ? 1.0f : accR) * sparkleBurst,
                            (coral ? 0.48f : accG) * sparkleBurst,
                            (coral ? 0.52f : accB) * sparkleBurst,
                            32f, 0.5f, 0.4f, 2f, 0f, 0f, 0f, 0f, 0f, sparkleBurst);
                }
            }

            if (dizzyPulse > 0.02f) {
                for (int i = 0; i < 3; i++) {
                    float ang = time * 5.5f + i * 2.094f;
                    float rad = 0.62f;
                    Matrix.setIdentityM(partMat, 0);
                    Matrix.translateM(partMat, 0,
                            (float) Math.cos(ang) * rad,
                            1.12f + (float) Math.sin(ang * 2f) * 0.06f,
                            (float) Math.sin(ang) * rad * 0.60f);
                    float sr = 0.052f * dizzyPulse;
                    Matrix.scaleM(partMat, 0, sr, sr, sr);
                    drawMeshEx(sphereMesh, partMat,
                            1.0f, 0.82f, 0.32f, 1f, 0.95f, 0.7f,
                            1.0f * dizzyPulse, 0.82f * dizzyPulse, 0.34f * dizzyPulse,
                            32f, 0.6f, 0.5f, 2f, 0f, 0f, 0f, 0f, 0f, 0.95f * dizzyPulse);
                }
            }

            if (chargePulse > 0.02f) {
                float expand = 0.72f + (1f - chargePulse) * 0.75f;
                Matrix.setIdentityM(partMat, 0);
                Matrix.translateM(partMat, 0, 0f, 0.08f, 0.08f);
                Matrix.rotateM(partMat, 0, time * 120f, 0f, 0f, 1f);
                Matrix.scaleM(partMat, 0, expand, expand, 1f);
                drawMeshEx(haloMesh, partMat,
                        0.45f, 0.95f, 0.65f, 0.65f, 1f, 0.8f,
                        0.45f * chargePulse, 1.0f * chargePulse, 0.68f * chargePulse,
                        48f, 0.6f, 0.5f, 2f, 0f, 0f, 0f, 0f, 0f, 0.85f * chargePulse);
            }
        }

        /**
         * Image 4: Cozy warm-gray/cream over-ear headphones + sleek silver laptop on soft desk!
         */
        private final float[] ikLeft = {0f, 0f, 1f}, ikRight = {0f, 0f, 1f};
        private final float[] ikLapMat = new float[16], ikRootInv = new float[16];
        private final float[] ikVecA = new float[4], ikVecB = new float[4];

        private void buildLapMat(float b, float[] out) {
            float sc = (0.65f + 0.35f * b) * LAP_SCALE;
            Matrix.setIdentityM(out, 0);
            Matrix.translateM(out, 0, LAP_X, LAP_Y + (1f - b) * -0.4f, LAP_Z);
            Matrix.rotateM(out, 0, LAP_YAW, 0f, 1f, 0f);
            Matrix.scaleM(out, 0, sc, sc, sc);
        }

        /**
         * Roll, pitch (degrees) and stretch that put a paw on its key spot. The arm mesh's
         * rest tip is rotated by roll (about Z) then pitch (about X) to point at the target.
         */
        private void solveTypingArm(boolean left, float[] out) {
            buildLapMat(1f, ikLapMat);
            ikVecA[0] = left ? PAW_L_X : PAW_R_X;
            ikVecA[1] = 0.018f + PAW_LIFT;
            ikVecA[2] = left ? PAW_L_Z : PAW_R_Z;
            ikVecA[3] = 1f;
            Matrix.multiplyMV(ikVecB, 0, ikLapMat, 0, ikVecA, 0);
            if (!Matrix.invertM(ikRootInv, 0, rootMat, 0)) return;
            Matrix.multiplyMV(ikVecA, 0, ikRootInv, 0, ikVecB, 0);
            float tx = ikVecA[0] - (left ? -0.35f : 0.35f);
            float ty = ikVecA[1] - 0.12f;
            float tz = ikVecA[2] - 0.04f;
            float rx = left ? -0.37f : 0.37f, ry = -0.74f, rz = 0.08f;
            float rl = (float) Math.sqrt(rx * rx + ry * ry + rz * rz);
            float tl = (float) Math.sqrt(tx * tx + ty * ty + tz * tz);
            if (tl < 1e-4f) return;
            rx /= rl; ry /= rl; rz /= rl;
            tx /= tl; ty /= tl; tz /= tl;
            float rxy = (float) Math.sqrt(rx * rx + ry * ry);
            double a0 = Math.atan2(ry, rx);
            double a1 = -Math.acos(Math.max(-1f, Math.min(1f, tx / rxy))); // keep the arm pointing down
            double y1 = rxy * Math.sin(a1);
            double pitch = Math.atan2(tz, ty) - Math.atan2(rz, y1);
            while (pitch > Math.PI) pitch -= 2 * Math.PI;
            while (pitch < -Math.PI) pitch += 2 * Math.PI;
            out[0] = (float) Math.toDegrees(a1 - a0);
            out[1] = (float) Math.toDegrees(pitch);
            out[2] = Math.max(0.85f, Math.min(1.4f, tl / rl));
        }

        private void drawHeadphonesAndLaptop(float b) {
            float sc = 0.65f + 0.35f * b;

            // 1. Over-ear Headband arching cleanly over the plush hood
            Matrix.setIdentityM(partMat, 0);
            Matrix.multiplyMM(partMat, 0, rootMat, 0, partMat, 0);
            Matrix.translateM(partMat, 0, 0f, 0.50f, 0.02f);
            Matrix.scaleM(partMat, 0, sc, sc, sc);
            drawMeshEx(headbandMesh, partMat,
                    0.66f, 0.63f, 0.59f,
                    0.88f, 0.86f, 0.82f, 0f, 0f, 0f,
                    42f, 0.22f, 0.22f, 2.5f, 0f, 0f, 0f, 0f, 0f, b);

            // 2. Left & right plush cushioned ear cups
            for (int side = -1; side <= 1; side += 2) {
                // Dark cushion pad
                Matrix.setIdentityM(partMat, 0);
                Matrix.multiplyMM(partMat, 0, rootMat, 0, partMat, 0);
                Matrix.translateM(partMat, 0, side * 0.535f, 0.45f, 0.04f);
                Matrix.scaleM(partMat, 0, sc, sc, sc);
                drawMeshEx(earCupMesh, partMat,
                        0.50f, 0.48f, 0.45f,
                        0.75f, 0.72f, 0.68f, 0f, 0f, 0f,
                        28f, 0.14f, 0.16f, 2.5f, 0f, 0f, 0f, 0f, 0f, b);

                // Warm cream outer ear cap plate (matching Image 4!)
                Matrix.setIdentityM(partMat, 0);
                Matrix.multiplyMM(partMat, 0, rootMat, 0, partMat, 0);
                Matrix.translateM(partMat, 0, side * 0.590f, 0.45f, 0.04f);
                Matrix.scaleM(partMat, 0, sc * 0.52f, sc * 0.76f, sc * 0.74f);
                drawMeshEx(earCupMesh, partMat,
                        0.84f, 0.80f, 0.72f,
                        0.96f, 0.94f, 0.90f, 0f, 0f, 0f,
                        56f, 0.28f, 0.20f, 2.4f, 0f, 0f, 0f, 0f, 0f, b);
            }

            // 3. Compact silver laptop centred in front of him, turned a touch so it reads in 3D.
            //    Lid sits on the far (viewer) edge of the deck with its screen facing Edison.
            float[] lapMat = new float[16];
            buildLapMat(b, lapMat);

            // Laptop base deck (brushed aluminum slab)
            Matrix.setIdentityM(partMat, 0);
            Matrix.multiplyMM(partMat, 0, lapMat, 0, partMat, 0);
            Matrix.scaleM(partMat, 0, LAP_HALF_W, 0.018f, LAP_HALF_D);
            drawMeshEx(slabMesh, partMat,
                    0.82f, 0.82f, 0.84f,
                    0.98f, 0.98f, 1.00f, 0.02f, 0.02f, 0.02f,
                    64f, 0.25f, 0.18f, 2.4f, 0f, 0f, 0f, 0.15f, 0f, b);

            // Laptop lid: hinge on the far edge, opened ~105 degrees (leans away from Edison)
            float[] lidMat = new float[16];
            Matrix.setIdentityM(lidMat, 0);
            Matrix.multiplyMM(lidMat, 0, lapMat, 0, lidMat, 0);
            Matrix.translateM(lidMat, 0, 0f, 0.012f, LAP_HALF_D);
            Matrix.rotateM(lidMat, 0, LAP_LID_TILT, 1f, 0f, 0f);
            Matrix.setIdentityM(partMat, 0);
            Matrix.multiplyMM(partMat, 0, lidMat, 0, partMat, 0);
            Matrix.translateM(partMat, 0, 0f, LAP_LID_HALF_H, 0f);
            Matrix.scaleM(partMat, 0, LAP_HALF_W, LAP_LID_HALF_H, 0.012f);
            drawMeshEx(slabMesh, partMat,
                    0.84f, 0.85f, 0.87f,
                    0.98f, 0.99f, 1.00f, 0.04f, 0.04f, 0.05f,
                    72f, 0.24f, 0.22f, 2.2f, 0f, 0f, 0f, 0.08f, 0f, b);

            // Solid desk in front of him: its back edge stops short of his belly and its front
            // face runs below the screen, so he sits behind it instead of sinking through it.
            float deskTop = LAP_Y - 0.018f;
            double dy = Math.toRadians(DESK_YAW);
            float dirX = (float) Math.sin(dy), dirZ = (float) Math.cos(dy);
            float cx = BODY_LAPTOP_X + dirX * (DESK_GAP + DESK_HALF_D);
            float cz = dirZ * (DESK_GAP + DESK_HALF_D);
            Matrix.setIdentityM(partMat, 0);
            Matrix.translateM(partMat, 0, cx, deskTop - DESK_HALF_H + (1f - b) * -0.4f, cz);
            Matrix.rotateM(partMat, 0, DESK_YAW, 0f, 1f, 0f);
            Matrix.scaleM(partMat, 0, DESK_HALF_W, DESK_HALF_H, DESK_HALF_D);
            drawMeshEx(slabMesh, partMat,
                    0.74f, 0.73f, 0.71f,
                    0.90f, 0.89f, 0.87f, 0f, 0f, 0f,
                    24f, 0.10f, 0.08f, 2.5f, 0f, 0f, 0f, 0.55f, 0f, b * 0.95f);
        }

        private static final float LAP_X = 0.22f, LAP_Y = -0.50f, LAP_Z = 0.80f, LAP_YAW = 34f;
        private static final float LAP_SCALE = 1.0f;
        private static final float DESK_HALF_H = 0.8f;
        /** Typing pose: arm pitch forward, inward roll, yaw (degrees) and tap lift. */
        private static final float TYPE_TAP = 7f; // degrees a paw lifts per keystroke
        /** Where each paw rests on the keyboard, in laptop-deck space (x across, z toward the lid). */
        private static final float PAW_L_X = -0.13f, PAW_L_Z = -0.10f, PAW_R_X = 0.14f, PAW_R_Z = -0.06f;
        private static final float PAW_LIFT = 0.07f; // paw tip above the deck surface
        private static final float CAM_LIFT = 0.70f;
        private static final float BODY_LAPTOP_X = -0.24f; // body shift while working
        private static final float DESK_YAW = 34f, DESK_GAP = 0.50f, DESK_HALF_W = 3.0f, DESK_HALF_D = 1.1f;
        private static final float LAP_HALF_W = 0.36f, LAP_HALF_D = 0.25f;
        private static final float LAP_LID_HALF_H = 0.26f, LAP_LID_TILT = 12f;

        /**
         * Image 1: Scalloped bright crimson 3D umbrella held overhead + soft falling raindrops!
         */
        private void drawRainUmbrella(float b) {
            float sc = 0.65f + 0.35f * b;

            // Umbrella handle pole
            Matrix.setIdentityM(partMat, 0);
            Matrix.multiplyMM(partMat, 0, rootMat, 0, partMat, 0);
            Matrix.translateM(partMat, 0, 0.06f, 0.84f, -0.10f);
            Matrix.rotateM(partMat, 0, -5f, 0f, 0f, 1f);
            Matrix.scaleM(partMat, 0, 0.020f * sc, 0.76f * sc, 0.020f * sc);
            drawMeshEx(slabMesh, partMat,
                    0.18f, 0.17f, 0.18f,
                    0.55f, 0.55f, 0.60f, 0f, 0f, 0f,
                    60f, 0.35f, 0.15f, 2f, 0f, 0f, 0f, 0f, 0f, b);

            // Bright crimson umbrella canopy dome arched over the hood (exact Image 1 silhouette!)
            Matrix.setIdentityM(partMat, 0);
            Matrix.multiplyMM(partMat, 0, rootMat, 0, partMat, 0);
            Matrix.translateM(partMat, 0, 0.02f, 1.06f, -0.04f);
            Matrix.rotateM(partMat, 0, -5f, 0f, 0f, 1f);
            Matrix.rotateM(partMat, 0, 16f, 1f, 0f, 0f);
            Matrix.scaleM(partMat, 0, sc, sc, sc);
            drawMeshEx(umbrellaCanopyMesh, partMat,
                    0.86f, 0.22f, 0.19f,
                    1.00f, 0.45f, 0.40f, 0.06f, 0.01f, 0.01f,
                    48f, 0.32f, 0.28f, 2.4f, 0f, 0f, 0f, 0f, 0f, b);

            // Subtle falling raindrop streaks around the umbrella
            for (int i = 0; i < 6; i++) {
                float phase = (time * 1.6f + i * 0.37f) % 1.0f;
                float rx = -0.95f + (i / 5f) * 1.90f;
                float ry = 1.45f - phase * 2.45f;
                float rz = (i % 2 == 0) ? 0.35f : -0.35f;
                Matrix.setIdentityM(partMat, 0);
                Matrix.translateM(partMat, 0, rx, ry, rz);
                Matrix.rotateM(partMat, 0, 8f, 0f, 0f, 1f);
                Matrix.scaleM(partMat, 0, 0.008f, 0.095f, 0.008f);
                drawMeshEx(sphereMesh, partMat,
                        0.68f, 0.84f, 1.00f,
                        0.85f, 0.94f, 1.00f,
                        0.45f * b, 0.65f * b, 0.85f * b,
                        32f, 0.3f, 0.2f, 2f, 0f, 0f, 0f, 0f, 0f, 0.42f * b);
            }
        }

        /**
         * Image 2: Glossy dark sunglasses + spiral notepad & pencil for LIVE memo recording!
         */
        private void drawNoteTakerProps(float b) {
            float sc = 0.65f + 0.35f * b;

            // Glossy dark sunglasses lenses over eyes + bridge
            for (int side = -1; side <= 1; side += 2) {
                Matrix.setIdentityM(partMat, 0);
                Matrix.multiplyMM(partMat, 0, rootMat, 0, partMat, 0);
                Matrix.translateM(partMat, 0, side * 0.165f, 0.482f, 0.515f);
                Matrix.scaleM(partMat, 0, 0.125f * sc, 0.092f * sc, 0.025f * sc);
                drawMeshEx(boxMesh, partMat,
                        0.05f, 0.05f, 0.06f,
                        0.72f, 0.76f, 0.84f, 0f, 0f, 0f,
                        180f, 0.95f, 0.38f, 2.4f, 0f, 0f, 0f, 0f, 0f, b);
            }
            // Sunglasses bridge
            Matrix.setIdentityM(partMat, 0);
            Matrix.multiplyMM(partMat, 0, rootMat, 0, partMat, 0);
            Matrix.translateM(partMat, 0, 0f, 0.515f, 0.518f);
            Matrix.scaleM(partMat, 0, 0.12f * sc, 0.018f * sc, 0.018f * sc);
            drawMeshEx(boxMesh, partMat,
                    0.06f, 0.06f, 0.07f,
                    0.50f, 0.50f, 0.55f, 0f, 0f, 0f,
                    90f, 0.5f, 0.2f, 2f, 0f, 0f, 0f, 0f, 0f, b);

            // Tiny white spiral notepad held in front
            Matrix.setIdentityM(partMat, 0);
            Matrix.multiplyMM(partMat, 0, rootMat, 0, partMat, 0);
            Matrix.translateM(partMat, 0, 0.22f, -0.04f, 0.58f);
            Matrix.rotateM(partMat, 0, -18f, 0f, 1f, 0f);
            Matrix.rotateM(partMat, 0, -10f, 0f, 0f, 1f);
            Matrix.scaleM(partMat, 0, 0.18f * sc, 0.22f * sc, 0.024f * sc);
            drawMeshEx(boxMesh, partMat,
                    0.96f, 0.95f, 0.92f,
                    1.0f, 1.0f, 1.0f, 0.08f, 0.08f, 0.07f,
                    24f, 0.12f, 0.10f, 2f, 0f, 0f, 0f, 0f, 0f, b);

            // Little amber pencil scribbling live notes!
            float scribble = (float) Math.sin(time * 16f) * 0.035f;
            Matrix.setIdentityM(partMat, 0);
            Matrix.multiplyMM(partMat, 0, rootMat, 0, partMat, 0);
            Matrix.translateM(partMat, 0, 0.04f + scribble, 0.02f + scribble * 0.6f, 0.64f);
            Matrix.rotateM(partMat, 0, -48f, 0f, 0f, 1f);
            Matrix.scaleM(partMat, 0, 0.018f * sc, 0.18f * sc, 0.018f * sc);
            drawMeshEx(boxMesh, partMat,
                    0.98f, 0.76f, 0.18f,
                    1.0f, 0.9f, 0.5f, 0.10f, 0.07f, 0.01f,
                    48f, 0.35f, 0.2f, 2f, 0f, 0f, 0f, 0f, 0f, b);
        }
    }
}
