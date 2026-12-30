package com.xgimi.airplay;

import android.content.Context;
import android.util.AttributeSet;
import android.widget.FrameLayout;

/**
 * Container that preserves the exact aspect ratio of the mirrored iPhone screen
 * (portrait 9:19.5 or landscape 16:9) on a 16:9 XGIMI projector wall, with Fit and Fill modes.
 */
public final class AspectRatioFrameLayout extends FrameLayout {

    private float videoAspectRatio = 16f / 9f;
    private boolean fillMode = false;

    public AspectRatioFrameLayout(Context context) {
        super(context);
    }

    public AspectRatioFrameLayout(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    public AspectRatioFrameLayout(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    public void setVideoSize(int width, int height) {
        if (width > 0 && height > 0) {
            float ratio = (float) width / (float) height;
            if (Math.abs(ratio - videoAspectRatio) > 0.005f) {
                videoAspectRatio = ratio;
                requestLayout();
            }
        }
    }

    public void setFillMode(boolean fill) {
        if (this.fillMode != fill) {
            this.fillMode = fill;
            requestLayout();
        }
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int parentWidth = MeasureSpec.getSize(widthMeasureSpec);
        int parentHeight = MeasureSpec.getSize(heightMeasureSpec);

        if (parentWidth <= 0 || parentHeight <= 0 || videoAspectRatio <= 0f) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
            return;
        }

        float viewAspectRatio = (float) parentWidth / (float) parentHeight;
        int targetWidth = parentWidth;
        int targetHeight = parentHeight;

        if (fillMode) {
            // Center-crop to fill the entire projection screen
            if (videoAspectRatio > viewAspectRatio) {
                targetWidth = Math.round(parentHeight * videoAspectRatio);
            } else {
                targetHeight = Math.round(parentWidth / videoAspectRatio);
            }
        } else {
            // Letterbox / pillarbox to preserve 100% of the iPhone screen
            if (videoAspectRatio > viewAspectRatio) {
                targetHeight = Math.round(parentWidth / videoAspectRatio);
            } else {
                targetWidth = Math.round(parentHeight * videoAspectRatio);
            }
        }

        super.onMeasure(
                MeasureSpec.makeMeasureSpec(targetWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(targetHeight, MeasureSpec.EXACTLY)
        );
    }
}
