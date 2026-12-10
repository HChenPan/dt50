package com.hchenpan.carplay.client;

import android.content.Context;
import android.util.AttributeSet;
import android.view.SurfaceView;

/**
 * 按视频原始比例约束尺寸的 SurfaceView（doc/13 阶段二：不拉伸变形）。
 * setRatio(videoW/videoH) 后 onMeasure 自动按比例约束宽/高：
 * 容器更宽 → 限宽（左右黑边）；容器更高 → 限高（上下黑边）。
 */
public class AspectRatioSurfaceView extends SurfaceView {
    private volatile double ratio; // videoW/videoH，<=0 时按容器默认

    public AspectRatioSurfaceView(Context c) {
        super(c);
    }

    public AspectRatioSurfaceView(Context c, AttributeSet attrs) {
        super(c, attrs);
    }

    public void setRatio(double r) {
        if (Math.abs(ratio - r) > 1e-6) {
            ratio = r;
            post(this::requestLayout);
        }
    }

    public double getRatio() {
        return ratio;
    }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        if (ratio <= 0) {
            super.onMeasure(wSpec, hSpec);
            return;
        }
        int w = MeasureSpec.getSize(wSpec);
        int h = MeasureSpec.getSize(hSpec);
        double containerRatio = (double) w / Math.max(h, 1);
        if (containerRatio > ratio) {
            w = (int) Math.round(h * ratio); // 容器更宽 → 限宽（左右黑边）
        } else {
            h = (int) Math.round(w / ratio); // 容器更高 → 限高（上下黑边）
        }
        setMeasuredDimension(Math.max(w, 1), Math.max(h, 1));
    }
}
