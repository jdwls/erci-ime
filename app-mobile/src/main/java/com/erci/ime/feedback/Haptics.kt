package com.erci.ime.feedback

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * 输入触感的唯一入口（M10 起，M12 升级触感方案）。
 *
 * - 应用内开关持久化在 SharedPreferences `erci_feedback` / `key_vibration_enabled`，默认开启。
 * - 按键、候选、工具条与辅助面板统一走 [tap]；长按语音与二级面板/确认动作使用 [longPress]。
 * - 优先采用厂商为 Android 11+ 调校的预定义触感（轻点 TICK，重按 HEAVY_CLICK/CLICK）；
 *   预定义不可用时尝试同代振动原语组合；只有旧版系统或能力不足时才退回 M10 的原始脉冲。
 *   这样既保留 IME 直接控制的 TOUCH 用途与应用内开关，也不让旧机失去触感。
 * - 同一时刻的重复脉冲做 32ms 节流，多指几乎同时落键不会叠加成连续震感；关闭时立即取消。
 * - 没有振动器、权限被 ROM 拒绝或服务异常时安静降级，输入动作绝不因触感失败而中断。
 */
object Haptics {

    const val PREFS_NAME = "erci_feedback"
    const val KEY_ENABLED = "key_vibration_enabled"
    const val DEFAULT_ENABLED = true

    /** 旧系统回退：18ms、约八成幅度的短促主脉冲。 */
    private const val LEGACY_TAP_DURATION_MS = 18L
    private const val LEGACY_TAP_AMPLITUDE = 200

    /** 旧系统回退：长按确认的双脉冲，与普通按键的单震区分。 */
    private val LEGACY_LONG_PRESS_TIMINGS = longArrayOf(0L, 16L, 28L, 24L)
    private val LEGACY_LONG_PRESS_AMPLITUDES = intArrayOf(0, 190, 0, 235)

    /** 多指并发时的最小脉冲间隔；正常打字间隔远大于此，不会吞掉独立按键。 */
    private const val MIN_PULSE_GAP_MS = 32L

    @Volatile
    private var initialized = false

    @Volatile
    private var enabled = DEFAULT_ENABLED

    @Volatile
    private var vibrator: Vibrator? = null

    @Volatile
    private var tapEffect: VibrationEffect? = null

    @Volatile
    private var longPressEffect: VibrationEffect? = null

    private var lastPulseAt: Long = Long.MIN_VALUE / 2

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { sp, key ->
        if (key == KEY_ENABLED) {
            enabled = sp.getBoolean(KEY_ENABLED, DEFAULT_ENABLED)
        }
    }

    /** 幂等初始化；任何触感入口与设置页都会先调用。 */
    @Synchronized
    fun ensure(context: Context) {
        if (initialized) return
        val app = context.applicationContext
        val sp = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        enabled = sp.getBoolean(KEY_ENABLED, DEFAULT_ENABLED)
        val resolved = resolveVibrator(app)
        vibrator = resolved
        if (resolved != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                tapEffect = modernTapEffect(resolved)
                longPressEffect = modernLongPressEffect(resolved)
            } else {
                tapEffect = legacyTapEffect()
                longPressEffect = legacyLongPressEffect()
            }
        }
        sp.registerOnSharedPreferenceChangeListener(prefListener)
        initialized = true
    }

    fun isEnabled(context: Context): Boolean {
        ensure(context)
        return enabled
    }

    /** 保存开关并立即生效；返回 true 表示值确实变化。关闭时取消尚未结束的振动。 */
    fun setEnabled(context: Context, value: Boolean): Boolean {
        ensure(context)
        if (value == enabled) return false
        enabled = value
        getPreferences(context).edit().putBoolean(KEY_ENABLED, value).apply()
        if (!value) {
            try {
                vibrator?.cancel()
            } catch (_: RuntimeException) {
                // 个别 ROM 的振动服务不可用；关闭开关本身已经生效。
            }
        }
        return true
    }

    /** 普通轻点：字母/功能/回车键、候选、工具泡泡与面板按钮的一记清脆短震。 */
    fun tap(context: Context) {
        ensure(context)
        tapEffect?.let(::pulse)
    }

    /** 长按/确认：例如按住空格启动语音、切换数字页，比普通按键更饱满。 */
    fun longPress(context: Context) {
        ensure(context)
        longPressEffect?.let(::pulse)
    }

    @android.annotation.TargetApi(Build.VERSION_CODES.S)
    private fun modernTapEffect(v: Vibrator): VibrationEffect {
        if (v.areAllEffectsSupported(VibrationEffect.EFFECT_TICK) ==
            Vibrator.VIBRATION_EFFECT_SUPPORT_YES
        ) {
            return VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)
        }
        if (v.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_TICK)) {
            return VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.8f)
                .compose()
        }
        return legacyTapEffect()
    }

    @android.annotation.TargetApi(Build.VERSION_CODES.S)
    private fun modernLongPressEffect(v: Vibrator): VibrationEffect {
        val heavy = v.areAllEffectsSupported(VibrationEffect.EFFECT_HEAVY_CLICK)
        if (heavy == Vibrator.VIBRATION_EFFECT_SUPPORT_YES) {
            return VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK)
        }
        val click = v.areAllEffectsSupported(VibrationEffect.EFFECT_CLICK)
        if (click == Vibrator.VIBRATION_EFFECT_SUPPORT_YES) {
            return VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK)
        }
        if (v.areAllPrimitivesSupported(
                VibrationEffect.Composition.PRIMITIVE_CLICK,
                VibrationEffect.Composition.PRIMITIVE_TICK,
            )
        ) {
            // 有起有收的两段式触感：主点击落下，短 tick 收尾；不同硬件各自调校包络。
            return VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.9f)
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.45f, 28)
                .compose()
        }
        if (v.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_CLICK)) {
            return VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.8f)
                .compose()
        }
        return legacyLongPressEffect()
    }

    private fun legacyTapEffect(): VibrationEffect =
        VibrationEffect.createOneShot(LEGACY_TAP_DURATION_MS, LEGACY_TAP_AMPLITUDE)

    private fun legacyLongPressEffect(): VibrationEffect =
        VibrationEffect.createWaveform(LEGACY_LONG_PRESS_TIMINGS, LEGACY_LONG_PRESS_AMPLITUDES, -1)

    @Suppress("DEPRECATION")
    private fun resolveVibrator(app: Context): Vibrator? {
        val v = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            app.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            app.getSystemService(Vibrator::class.java)
        }
        return v?.takeIf { it.hasVibrator() }
    }

    private fun pulse(effect: VibrationEffect) {
        if (!enabled) return
        val v = vibrator ?: return
        val now = SystemClock.uptimeMillis()
        if (now - lastPulseAt < MIN_PULSE_GAP_MS) return
        lastPulseAt = now
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                v.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH))
            } else {
                v.vibrate(effect)
            }
        } catch (_: RuntimeException) {
            // 无振动器、厂商服务拒绝或权限受限时安静降级；输入处理不能因此崩溃。
        }
    }

    private fun getPreferences(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
