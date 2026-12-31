package com.jhotadhari.reactnative.mapsforge.vtm.ext.pathcolorramp;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.oscim.backend.GL;
import org.oscim.core.Tile;
import org.oscim.layers.vector.geometries.Drawable;
import org.oscim.layers.vector.geometries.LineDrawable;
import org.oscim.layers.vector.geometries.Style;
import org.oscim.map.Map;
import org.oscim.renderer.bucket.LineBucket;
import org.oscim.renderer.bucket.LineTexBucket;
import org.oscim.theme.styles.LineStyle;
import org.oscim.utils.SpatialIndex;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.ConcurrentHashMap;

import org.oscim.renderer.GLUtils;

import static org.oscim.backend.GLAdapter.gl;

/**
 * A {@link com.jhotadhari.reactnative.mapsforge.vtm.layer.VectorLayer} subclass
 * that supports per-segment data values for color-ramp rendering.
 *
 * <h3>How it works</h3>
 * <ol>
 *   <li>Callers add {@link LineDrawable}s via
 *       {@link #addLineDrawableWithValues(LineDrawable, float[])} instead of
 *       the normal {@link #add(Drawable)}.</li>
 *   <li>The per-segment {@code float[]} values (normalized 0–1) are stored in a
 *       {@link ConcurrentHashMap} keyed by the drawable.</li>
 *   <li>During {@link #draw(Task, int, Drawable, Style)}, when a drawable has
 *       associated values, the line is drawn via
 *       {@link #drawLineWithValues(Task, int, Geometry, Style, float[])} which
 *       passes values to the shadowed {@link LineBucket#addLine(float[], int[], int, boolean, float[])}
 *       overload.</li>
 *   <li>The color-ramp texture is uploaded on the GL thread by
 *       {@link LineBucket.Renderer#draw} from a static volatile buffer
 *       set by {@link #setColorRampStops} on the bridge thread.</li>
 * </ol>
 *
 * <p><b>Limitation:</b> the color-ramp texture is a single static singleton
 * ({@link LineBucket.Renderer#sColorRampTexID}).  Only one color ramp can be
 * active per MapView at a time.  Multiple layers with different ramps will
 * all render with the most recently uploaded ramp.
 */
public class ColorRampVectorLayer extends com.jhotadhari.reactnative.mapsforge.vtm.layer.VectorLayer {

    /** Maps each LineDrawable to its per-segment normalized values (0–1). */
    private final java.util.Map<Drawable, float[]> drawableValues = new ConcurrentHashMap<>();

    /** Hash of the current color ramp, which all layers share. */
    private static volatile int sRampStamp;

    /** All layers that exist: they have to be drawn again when the ramp changes. */
    private static final java.util.Set<ColorRampVectorLayer> sLayers = java.util.Collections
            .synchronizedSet(java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>()));

    // ── Constructors ──────────────────────────────────────────────────────

    public ColorRampVectorLayer(@NonNull Map map) {
        super(map);
        sLayers.add(this);
    }

    public ColorRampVectorLayer(@NonNull Map map, @NonNull String uuid,
                                boolean supportsGestures,
                                @Nullable GestureListener gestureListener,
                                float gestureScreenDistance) {
        super(map, uuid, supportsGestures, gestureListener, gestureScreenDistance);
        sLayers.add(this);
    }

    // ── Public API ────────────────────────────────────────────────────────

    /**
     * Adds a {@link LineDrawable} with per-segment data values for color-ramp
     * rendering. Each value in {@code segmentValues} corresponds to one segment
     * of the line (length must equal the number of coordinates − 1).
     *
     * @param drawable      the line drawable to add
     * @param segmentValues per-segment normalized values (0–1); one per segment
     */
    public void addLineDrawableWithValues(@NonNull LineDrawable drawable,
                                          @NonNull float[] segmentValues) {
        drawableValues.put(drawable, segmentValues);
        add(drawable);
    }

    @Override
    public synchronized void remove(@NonNull Drawable drawable) {
        drawableValues.remove(drawable);
        super.remove(drawable);
    }

    @Override
    public synchronized void clearDrawables() {
        drawableValues.clear();
        super.clearDrawables();
    }

    // ── Color-ramp texture management ──────────────────────────────────────

    /**
     * Builds a 256×1 RGBA8 pixel array from an array of hex color stops
     * (e.g. {@code "#440154"}) and defers the GPU upload to the GL thread.
     *
     * <p>OpenGL calls must happen on the GL thread.  We build the pixel
     * buffer here (bridge thread) and store it in a static volatile field
     * on {@link LineBucket.Renderer}.  The next
     * {@link LineBucket.Renderer#draw} call (GL thread) picks it up,
     * creates the GL texture, and stores the ID in
     * {@link LineBucket.Renderer#sColorRampTexID}.
     *
     * @param colorRampStops array of hex color strings (at least 2)
     */
    public void setColorRampStops(@NonNull String[] colorRampStops) {
        if (colorRampStops.length < 2) {
            return;
        }

        // Build a 256×1 RGBA8 pixel array.
        int width = 256;
        ByteBuffer buffer = ByteBuffer.allocateDirect(width * 4);
        buffer.order(ByteOrder.nativeOrder());

        int numStops = colorRampStops.length;
        for (int x = 0; x < width; x++) {
            float t = (float) x / (width - 1);

            // Find the two stops that bracket t.
            int idx = (int) (t * (numStops - 1));
            if (idx >= numStops - 1) {
                idx = numStops - 2;
            }
            float localT = (t - (float) idx / (numStops - 1)) * (numStops - 1);
            localT = Math.max(0f, Math.min(1f, localT));

            int c1 = parseHexColor(colorRampStops[idx]);
            int c2 = parseHexColor(colorRampStops[idx + 1]);

            int r = lerp((c1 >> 16) & 0xFF, (c2 >> 16) & 0xFF, localT);
            int g = lerp((c1 >> 8) & 0xFF, (c2 >> 8) & 0xFF, localT);
            int b = lerp(c1 & 0xFF, c2 & 0xFF, localT);

            buffer.put((byte) r);
            buffer.put((byte) g);
            buffer.put((byte) b);
            buffer.put((byte) 0xFF);
        }
        buffer.flip();

        // Store for deferred upload on the GL thread (via LineBucket.Renderer).
        synchronized (org.oscim.renderer.bucket.LineBucket.Renderer.sPendingLock) {
            org.oscim.renderer.bucket.LineBucket.Renderer.sPendingRampBuffer = buffer;
            org.oscim.renderer.bucket.LineBucket.Renderer.sPendingRampWidth = width;
            org.oscim.renderer.bucket.LineBucket.Renderer.sPendingRampUpload = true;
        }

        int rampStamp = java.util.Arrays.hashCode(colorRampStops);
        if (rampStamp != sRampStamp) {
            sRampStamp = rampStamp;
            // Lines on the 3D terrain may have been drawn with the old ramp.
            java.util.List<ColorRampVectorLayer> layers;
            synchronized (sLayers) {
                layers = new java.util.ArrayList<>(sLayers);
            }
            for (ColorRampVectorLayer layer : layers) {
                layer.update();
            }
        }
    }

    /**
     * Releases the color-ramp texture. Call when the layer is destroyed.
     * Must be called from the GL render thread.
     */
    public void releaseColorRampTexture() {
        int texID = LineBucket.Renderer.sColorRampTexID;
        if (texID != 0) {
            GLUtils.glDeleteTextures(1, new int[]{texID});
            LineBucket.Renderer.sColorRampTexID = 0;
        }
    }

    // ── 3D terrain and globe ───────────────────────────────────────────────

    /**
     * On the ground a line is only drawn again when its stamp changes, so the
     * colors have to be part of it.
     */
    @Override
    protected int getStamp(Drawable d) {
        int stamp = super.getStamp(d);
        float[] values = drawableValues.get(d);
        return values == null ? stamp
                : 31 * (31 * stamp + java.util.Arrays.hashCode(values)) + sRampStamp;
    }

    // ── Rendering override ─────────────────────────────────────────────────

    @Override
    protected void draw(Task t, int level, Drawable d, Style style) {
        // Intercept LineDrawables that have per-segment values.
        if (d instanceof LineDrawable) {
            float[] values = drawableValues.get(d);
            if (values != null) {
                drawLineWithValues(t, level, d, style, values);
                return;
            }
        }
        // Fall through to standard rendering.  Clear any stale colour-
        // ramp state that may have been set by a prior value-bearing
        // drawable that used the same LineBucket in this update cycle.
        LineBucket ll = t.buckets.getLineBucket(level);
        ll.mHasColorRamp = false;
        ll.mColorRampTexID = 0;
        super.draw(t, level, d, style);
    }

    /**
     * Modified version of {@code org.oscim.layers.vector.VectorLayer#drawLine}
     * that passes per-segment values through to
     * {@link LineBucket#addLine(float[], int[], int, boolean, float[])}.
     */
    protected void drawLineWithValues(Task t, int level,
                                      Drawable drawable,
                                      Style style,
                                      float[] values) {

        // ── Stippled / textured lines use LineTexBucket which lacks
        //     a_value / u_colorRamp support. Colour-ramp values are
        //     silently ignored for these styles.
        if (style.stipple != 0 || style.texture != null) {
            super.draw(t, level, drawable, style);
            return;
        }

        org.locationtech.jts.geom.Geometry line = drawable.getGeometry();
        LineBucket ll = t.buckets.getLineBucket(level);
        // Mark this bucket as having color-ramp data so the GL-thread
        // Renderer selects the value shader.  mHasColorRamp is always set
        // to true — the Renderer falls back to the default 1×1 white
        // texture when sColorRampTexID hasn't been uploaded yet, so the
        // path renders white (not black) on the very first frame.
        // The per-bucket mColorRampTexID is a best-effort snapshot of
        // sColorRampTexID taken during the update phase; the Renderer
        // ignores it for binding and instead uses sColorRampTexID directly
        // to avoid stale-texture races when a new ramp replaces the old one.
        ll.mHasColorRamp = true;
        ll.mColorRampTexID = LineBucket.Renderer.sColorRampTexID;
        if (ll.line == null) {
            ll.line = LineStyle.builder()
                    .reset()
                    .blur(style.blur)
                    .cap(style.cap)
                    .color(style.strokeColor)
                    .fixed(style.fixed)
                    .heightOffset(style.heightOffset)
                    .level(0)
                    .randomOffset(style.randomOffset)
                    .stipple(style.stipple)
                    .stippleColor(style.stippleColor)
                    .stippleWidth(style.stippleWidth)
                    .strokeIncrease(style.strokeIncrease)
                    .strokeWidth(style.strokeWidth)
                    .texture(style.texture)
                    .transparent(style.transparent)
                    .build();
            ll.setDropDistance(style.dropDistance);
            if (ll instanceof LineTexBucket)
                ((LineTexBucket) ll).setTexRepeat(style.textureRepeat);
        }

        if (!style.fixed && style.strokeIncrease > 1)
            ll.scale = (float) Math.pow(style.strokeIncrease,
                    Math.max(t.position.getZoom() - 12, 0));

        for (int i = 0; i < line.getNumGeometries(); i++) {
            org.locationtech.jts.geom.LineString ls =
                    (org.locationtech.jts.geom.LineString) line.getGeometryN(i);
            mConverter.transformLineString(mGeom.clear(), ls);

            if (!mClipper.clip(mGeom))
                continue;

            ll.addLine(mGeom.points, mGeom.index, -1, false, values);
        }
    }

    // ── Internal helpers ───────────────────────────────────────────────────

    private static int lerp(int a, int b, float t) {
        return Math.round(a + (b - a) * t);
    }

    private static int parseHexColor(@NonNull String hex) {
        try {
            String h = hex;
            if (h.startsWith("#")) {
                h = h.substring(1);
            }
            if (h.length() == 3) {
                // Short form: #RGB → #RRGGBB
                int r = Integer.parseInt(h.substring(0, 1), 16);
                int g = Integer.parseInt(h.substring(1, 2), 16);
                int b = Integer.parseInt(h.substring(2, 3), 16);
                return (0xFF << 24) | (r * 0x11 << 16) | (g * 0x11 << 8) | (b * 0x11);
            }
            return (0xFF << 24) | Integer.parseInt(h, 16);
        } catch (NumberFormatException | StringIndexOutOfBoundsException e) {
            // Malformed hex from JS — fall back to opaque white.
            return 0xFFFFFFFF;
        }
    }
}
