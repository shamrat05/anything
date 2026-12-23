package dev.fastsearch.android;

import android.content.Context;
import android.graphics.Color;
import android.graphics.RectF;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;

/** Native selection artwork, kept separate from the file icon or thumbnail. */
final class FileSelectionMark {
    private FileSelectionMark() { }

    static Drawable create(Context context, UiTheme theme) {
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(theme.accent);
        Drawable check = context.getDrawable(R.drawable.ic_check).mutate();
        check.setTint(theme.dark ? 0xFF0D1722 : Color.WHITE);
        return new LayerDrawable(new Drawable[]{circle, check});
    }

    /** Selection follows the rendered artwork; the app-origin badge stays in the cell corner. */
    static final class Picture extends FrameLayout {
        private final RectF artwork = new RectF();
        private ImageView icon, badge, owner;
        private int corner;

        Picture(Context context) {
            super(context);
            // The inset belongs to the primary artwork, not the corner overlays. Keep
            // clipping at the cell boundary while allowing a whole badge in that inset.
            setClipToPadding(false);
        }

        void marks(ImageView icon, ImageView badge) { this.icon=icon; this.badge=badge; }
        /** On a tile with round corners the mark stays this far inside, so the corner does not cut it. */
        void corner(int inset) { this.corner=inset; }
        void ownerMark(ImageView mark) { this.owner=mark; }

        @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
            super.onLayout(changed,l,t,r,b);
            if(icon==null || badge==null) return;
            Drawable drawable=icon.getDrawable();
            artwork.set(0,0,icon.getWidth(),icon.getHeight());
            if(drawable!=null && !drawable.getBounds().isEmpty()) {
                artwork.set(drawable.getBounds());
                icon.getImageMatrix().mapRect(artwork);
                if(!artwork.intersect(0,0,icon.getWidth(),icon.getHeight()))
                    artwork.set(0,0,icon.getWidth(),icon.getHeight());
            }
            int width=badge.getMeasuredWidth(), height=badge.getMeasuredHeight();
            int left=Math.max(0,Math.min(getWidth()-width,icon.getLeft()+Math.round(artwork.right)-width/3));
            int top=Math.max(0,Math.min(getHeight()-height,icon.getTop()+Math.round(artwork.top)-height/2));
            if(corner>0){
                left=Math.max(0,Math.min(left,getWidth()-corner-width));
                top=Math.max(top,Math.min(corner,Math.max(0,getHeight()-height)));
            }
            if(owner!=null){
                int edge=Math.max(1,Math.round(getResources().getDisplayMetrics().density*3));
                int ow=owner.getMeasuredWidth(),oh=owner.getMeasuredHeight();
                int ox=Math.max(0,getWidth()-edge-ow);
                int oy=Math.max(0,Math.min(edge,getHeight()-oh));
                // Async ownership can arrive before or after the first layout. An invisible
                // overlay reserves the exact same corner geometry as a drawable one.
                owner.layout(ox,oy,ox+ow,oy+oh);
                if(owner.getVisibility()==VISIBLE&&left<ox+ow&&left+width>ox&&top<oy+oh&&top+height>oy)
                    left=Math.max(0,ox-edge-width);
            }
            badge.layout(left,top,left+width,top+height);
        }
    }

    static GradientDrawable outline(UiTheme theme, int width, int radius) {
        GradientDrawable border = new GradientDrawable();
        border.setColor(Color.TRANSPARENT);
        border.setStroke(width, theme.selectionLine());
        border.setCornerRadius(radius);
        return border;
    }
}
