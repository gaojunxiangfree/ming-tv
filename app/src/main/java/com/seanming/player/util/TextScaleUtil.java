package com.seanming.player.util;

import android.util.TypedValue;
import android.widget.TextView;

import com.seanming.player.App;

/**
 * 动态文字大小: 依据设置页"文字大小"全局缩放系数对 UI 文字进行缩放.
 * 档位: "0" 标准(1.0) / "1" 偏大(1.15) / "2" 超大(1.3).
 */
public class TextScaleUtil {

    /** 用户在设置页选择的缩放系数(不含电视档额外加成) */
    public static float userScale() {
        String v = PrefUtils.get(PrefUtils.K_TEXT_SCALE, "0");
        switch (v) {
            case "1": return 1.15f;
            case "2": return 1.3f;
            default: return 1.0f;
        }
    }

    public static float scale() {
        float s = userScale();
        // 电视/投影仪档额外加大(投影距离远), 覆盖代码里以基准 sp 创建的视图
        if (App.get() != null && ScreenUtil.deviceTier(App.get()) == ScreenUtil.TIER_TV) {
            s *= 1.15f;
        }
        return s;
    }

    /** 把基准 sp 字号按全局缩放后设置到 TextView */
    public static void apply(TextView tv, float baseSp) {
        if (tv == null) return;
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, baseSp * scale());
    }

    /**
     * 用按档位分流的字号资源(手机/平板/电视各不同)设置文字, 只叠加用户在设置页选的缩放.
     * 资源本身已按档位给足尺寸, 所以不再叠加电视档的额外 15%.
     */
    public static void applyDimen(TextView tv, int dimenRes) {
        if (tv == null) return;
        float px = tv.getResources().getDimension(dimenRes);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, px * userScale());
    }
}
