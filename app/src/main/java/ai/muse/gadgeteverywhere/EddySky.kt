package ai.muse.gadgeteverywhere

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin

/** The drawing space is 1,000 units high. Static backdrop layers are cached offscreen for 60/90fps. */
internal class EddySky {
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val ring = RectF()
    private val backdropBounds = RectF(-BACKDROP_HALF, -BACKDROP_HALF, BACKDROP_HALF, BACKDROP_HALF)
    private val path = Path()
    private val star = Path().apply {
        moveTo(0f, -1.25f)
        quadTo(.08f, -.12f, 1f, 0f)
        quadTo(.08f, .12f, 0f, 1.25f)
        quadTo(-.08f, .12f, -1f, 0f)
        quadTo(-.08f, -.12f, 0f, -1.25f)
    }

    // Pre-filtered visible stars in flat primitive arrays (zero per-frame skips/allocations).
    private val starCount: Int
    private val starX: FloatArray
    private val starY: FloatArray
    private val starSize: FloatArray
    private val starColor: IntArray
    private val starPhase: DoubleArray

    private val halo = RadialGradient(0f, 0f, 585f,
        intArrayOf(0xFF133454.toInt(),0xFF0B1E3B.toInt(),0xFF040A19.toInt(),Color.BLACK),
        floatArrayOf(0f,.48f,.78f,1f),Shader.TileMode.CLAMP)
    private val light = RadialGradient(0f,0f,1f,0xA58AE9FF.toInt(),0x000F84FF,Shader.TileMode.CLAMP)
    private val rail = LinearGradient(-420f,0f,420f,0f,
        intArrayOf(0x006DBFFF,0x6777DEFF,0x313B7DEB,0x965B87FA.toInt(),0x006DBFFF),
        null,Shader.TileMode.CLAMP)

    private var backdrop: Bitmap? = null
    private var backdropScale = -1f
    private var backdropSleep = false

    init {
        val xs = ArrayList<Float>(48)
        val ys = ArrayList<Float>(48)
        val sizes = ArrayList<Float>(48)
        val colors = ArrayList<Int>(48)
        val phases = ArrayList<Double>(48)
        for (n in 0 until 56) {
            val i = n * 3
            val x = ((n * 347 + 31) % 1021 - 510).toFloat()
            val y = ((n * 233 + n * n * 7 + 111) % 851 - 425).toFloat()
            val size = if (n % 9 == 0) 8f + n % 6 else 1.2f + n % 3 * .65f
            if (x * x + y * y < 73000f || (y < -323f && x < -230f)) continue
            xs.add(x)
            ys.add(y)
            sizes.add(size)
            colors.add(if (i % 2 == 0) 0xFF92CAFF.toInt() else 0xFFACB8FF.toInt())
            phases.add(i * 31.0)
        }
        starCount = xs.size
        starX = FloatArray(starCount) { xs[it] }
        starY = FloatArray(starCount) { ys[it] }
        starSize = FloatArray(starCount) { sizes[it] }
        starColor = IntArray(starCount) { colors[it] }
        starPhase = DoubleArray(starCount) { phases[it] }
    }

    private fun glow(c: Canvas,x: Float,y: Float,rx: Float,ry: Float,alpha: Int) {
        c.save()
        c.translate(x,y)
        c.scale(rx,ry)
        ink.style = Paint.Style.FILL
        ink.shader = light
        ink.alpha = alpha
        c.drawCircle(0f,0f,1f,ink)
        ink.shader = null
        c.restore()
    }

    private fun ensureBackdrop(scale: Float, sleep: Boolean): Bitmap? {
        val existing = backdrop
        if (existing != null && !existing.isRecycled &&
            abs(backdropScale - scale) < 0.01f && backdropSleep == sleep) {
            return existing
        }
        existing?.recycle()
        backdrop = null
        val px = ceil(BACKDROP_HALF * 2f * scale).toInt().coerceIn(256, 1400)
        val bmp = try {
            Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        } catch (_: OutOfMemoryError) {
            return null
        }
        val off = Canvas(bmp)
        val s = px / (BACKDROP_HALF * 2f)
        off.translate(px / 2f, px / 2f)
        off.scale(s, s)
        // 1. Ambient radial halo
        ink.style = Paint.Style.FILL
        ink.shader = halo
        ink.alpha = if (sleep) 178 else 240
        off.drawCircle(0f, 0f, 585f, ink)
        ink.shader = null
        // 2. Static tilted orbital rail & arcs
        off.save()
        off.rotate(-25f)
        ring.set(-467f, -253f, 467f, 253f)
        ink.style = Paint.Style.STROKE
        ink.strokeWidth = 1.65f
        ink.shader = rail
        ink.alpha = 210
        off.drawOval(ring, ink)
        ink.shader = null
        ink.color = 0x405BAAF3
        ink.strokeWidth = 1.25f
        off.drawArc(-395f, -395f, 395f, 395f, 163f, 89f, false, ink)
        off.drawArc(-395f, -395f, 395f, 395f, 19f, 65f, false, ink)
        off.restore()
        // 3. Static ground glow
        glow(off, 0f, 357f, 270f, 49f, if (sleep) 57 else 94)
        backdrop = bmp
        backdropScale = scale
        backdropSleep = sleep
        return bmp
    }

    fun release() {
        backdrop?.recycle()
        backdrop = null
        backdropScale = -1f
    }

    fun draw(c: Canvas,cx: Float,cy: Float,scale: Float,t: Double,sleep: Boolean,accent: Int,amplitude: Float) {
        c.save()
        c.translate(cx,cy)
        c.scale(scale,scale)
        val cached = ensureBackdrop(scale, sleep)
        if (cached != null) {
            c.drawBitmap(cached, null, backdropBounds, bmpPaint)
        } else {
            ink.style = Paint.Style.FILL
            ink.shader = halo
            ink.alpha = if (sleep) 178 else 240
            c.drawCircle(0f,0f,585f,ink)
            ink.shader = null
        }
        ink.style = Paint.Style.FILL
        val tStar = t * 0.67
        for (idx in 0 until starCount) {
            val x = starX[idx]
            val y = starY[idx]
            val size = starSize[idx]
            ink.color = starColor[idx]
            ink.alpha = (128 + 65 * sin(tStar + starPhase[idx])).toInt()
            if (size < 4f) c.drawCircle(x,y,size,ink) else {
                c.save(); c.translate(x,y); c.scale(size,size); c.drawPath(star,ink); c.restore()
            }
        }
        c.save()
        c.rotate(-25f)
        if (cached == null) {
            ring.set(-467f,-253f,467f,253f)
            ink.style = Paint.Style.STROKE
            ink.strokeWidth = 1.65f
            ink.shader = rail
            ink.alpha = 210
            c.drawOval(ring,ink)
            ink.shader = null
            ink.color = 0x405BAAF3
            ink.strokeWidth = 1.25f
            c.drawArc(-395f,-395f,395f,395f,163f,89f,false,ink)
            c.drawArc(-395f,-395f,395f,395f,19f,65f,false,ink)
        }
        for (n in 0..1) {
            val a = t * .042 + n * 3.14159
            val px = 467f*cos(a).toFloat()
            val py = 253f*sin(a).toFloat()
            glow(c,px,py,32f,32f,135)
            ink.style = Paint.Style.FILL
            ink.color = if (n == 0) 0xFFB4F5FF.toInt() else 0xFFAAABFF.toInt()
            c.drawCircle(px,py,5.6f,ink)
        }
        c.restore()
        if (cached == null) glow(c,0f,357f,270f,49f,if (sleep) 57 else 94)
        ink.style = Paint.Style.STROKE
        ink.strokeWidth = 2.2f
        ink.color = accent
        ink.alpha = if (sleep) 58 else 114
        val r = 180f + amplitude * 43f
        c.drawOval(-r,333f,r,382f,ink)
        ink.alpha = if (sleep) 22 else 48
        c.drawOval(-r-54f,322f,r+54f,393f,ink)
        c.restore()
    }

    companion object {
        private const val BACKDROP_HALF = 590f
    }

    /** Small monochrome line icons with consistent weight independent of font and Android version. */
    fun icon(c: Canvas,name: String,x: Float,y: Float,size: Float,color: Int) {
        c.save()
        c.translate(x,y)
        c.scale(size/24f,size/24f)
        ink.style = Paint.Style.STROKE
        ink.strokeWidth = 1.8f
        ink.color = color
        path.reset()
        when (name) {
            "tasks" -> {
                c.drawRoundRect(-9f,-9f,9f,9f,5f,5f,ink)
                path.moveTo(-4f,0f); path.lineTo(-1f,3f); path.lineTo(4.5f,-3f)
            }
            "bell" -> {
                path.moveTo(-9f,5.5f); path.cubicTo(-4f,1f,-10f,-9f,0f,-9f)
                path.cubicTo(10f,-9f,4f,1f,9f,5.5f); path.close()
                path.moveTo(-2.5f,9f); path.quadTo(0f,11.5f,2.5f,9f)
            }
            "saved" -> {
                path.moveTo(-7.5f,10f); path.lineTo(-7.5f,-6f); path.quadTo(-7.5f,-10f,-4f,-10f)
                path.lineTo(4f,-10f); path.quadTo(7.5f,-10f,7.5f,-6f)
                path.lineTo(7.5f,10f); path.lineTo(0f,5f); path.close()
            }
            "moon" -> {
                path.moveTo(9f,3f); path.cubicTo(2f,6f,-4f,-2f,-1f,-9f)
                path.cubicTo(-12f,-7f,-12f,8f,-1f,9f); path.quadTo(5f,10f,9f,3f)
                ink.style = Paint.Style.FILL
                c.save(); c.translate(5f,-5f); c.scale(3.4f,3.4f); c.drawPath(star,ink); c.restore()
                ink.style = Paint.Style.STROKE
            }
            "bolt" -> {
                path.moveTo(2f,-10f); path.lineTo(-7f,2f); path.lineTo(-1f,2f)
                path.lineTo(-2f,10f); path.lineTo(7f,-2f); path.lineTo(1f,-2f); path.close()
                ink.style = Paint.Style.FILL
            }
            "chevron" -> { path.moveTo(-3f,-6f); path.lineTo(3f,0f); path.lineTo(-3f,6f) }
            "eddy" -> {
                ink.strokeWidth=3.4f
                c.drawLine(-7f,-6f,-7f,-1f,ink); c.drawLine(7f,-6f,7f,-1f,ink)
                ink.strokeWidth=2.2f
                path.moveTo(-6f,4f); path.quadTo(0f,10f,6f,4f)
            }
        }
        c.drawPath(path,ink)
        c.restore()
    }
}
