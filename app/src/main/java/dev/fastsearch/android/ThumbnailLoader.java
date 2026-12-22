package dev.fastsearch.android;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.graphics.drawable.Drawable;
import android.graphics.pdf.PdfRenderer;
import android.media.MediaMetadataRetriever;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.system.OsConstants;
import android.widget.ImageView;
import dev.fastsearch.core.FileEntry;
import java.lang.ref.WeakReference;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Visible-only requests; reusable bitmaps are owned by ThumbnailStore, never by an Activity. */
final class ThumbnailLoader implements AutoCloseable {
    private final Context context;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final ThreadPoolExecutor workers=new ThreadPoolExecutor(2,2,15,TimeUnit.SECONDS,new ArrayBlockingQueue<>(48),r->{Thread t=new Thread(r,"file-thumbnail");t.setPriority(Thread.MIN_PRIORITY);return t;},new ThreadPoolExecutor.AbortPolicy());
    private final java.util.WeakHashMap<ImageView,Request> bindings=new java.util.WeakHashMap<>();
    private final java.util.Map<String,Job> jobs=new java.util.HashMap<>();
    private final java.util.LinkedHashMap<String,Long> unavailable=new java.util.LinkedHashMap<String,Long>(128,.75f,true){@Override protected boolean removeEldestEntry(java.util.Map.Entry<String,Long> entry){return size()>256;}};
    private final Runnable dispatch=this::dispatchVisible;
    private volatile boolean closed;
    private boolean paused, scheduled, flinging;
    // Only queue overflow needs another scheduling pass on completion. Bind, layout,
    // scrolling and file change events already schedule their own viewport checks.
    private boolean waitingForCapacity;
    private final android.graphics.Rect visibleBounds = new android.graphics.Rect();
    private final java.util.concurrent.atomic.AtomicInteger sourceDecodes=new java.util.concurrent.atomic.AtomicInteger(),diskHits=new java.util.concurrent.atomic.AtomicInteger();
    ThumbnailLoader(Context context){this.context=context.getApplicationContext();ThumbnailStore.register(this.context);workers.allowCoreThreadTimeOut(true);}
    private static final class Request {
        boolean validate;
        final String key,packageName;final FileEntry entry;final int edge;final boolean root,pdf,fitted,archive;
        Request(String key,FileEntry entry,int edge,boolean root,boolean pdf,boolean fitted,boolean archive,String packageName){this.key=key;this.entry=entry;this.edge=edge;this.root=root;this.pdf=pdf;this.fitted=fitted;this.archive=archive;this.packageName=packageName;}
    }
    void bind(ImageView view,FileEntry entry,int edge,boolean root){bind(view,entry,edge,root,false);}
    void bindPreview(ImageView view,FileEntry entry,int edge,boolean root){bind(view,entry,edge,root,true);}
    private void bind(ImageView view,FileEntry entry,int edge,boolean root,boolean fitted){
        int category=FileTypes.category(entry),bucket=edge<=96?96:edge<=192?192:384;
        float density=context.getResources().getDisplayMetrics().density;
        String extension=entry.directory?"":FileSubtypes.extension(entry);
        boolean pdf=(fitted||edge>=80*density)&&extension.equals("pdf"),svg=extension.equals("svg")||extension.equals("svgz");
        boolean apk=ArchiveAppIcon.supports(entry);
        if(apk)bucket=128;
        if(!closed&&(category==6||category==7||pdf||svg||apk)){
            watch(view);boolean fit=fitted||pdf||svg||apk;
            String key=entry.path()+'\0'+entry.modified+':'+entry.size+':'+root+':'+bucket;
            boolean same=key.equals(view.getTag());view.setTag(key);
            Request previous = bindings.get(view);
            if (previous == null || !previous.key.equals(key) || previous.fitted != fit || previous.entry!=entry){
                Request next=new Request(key,entry,bucket,root,pdf,fit,apk,null);
                next.validate=true;
                bindings.put(view,next);
            }
            if(same&&view.getDrawable() instanceof android.graphics.drawable.BitmapDrawable){view.setScaleType(fit?ImageView.ScaleType.FIT_CENTER:ImageView.ScaleType.CENTER_CROP);viewportChanged();return;}
            Bitmap cached=ThumbnailStore.get(key);if(cached!=null){apply(view,cached,fit);viewportChanged();return;}
            viewportChanged();
        }else {view.setTag(null);if(bindings.remove(view)!=null)viewportChanged();}
        placeholder(view,category,extension,edge,density);
    }
    private void placeholder(ImageView view,int category,String extension,int edge,float density){
        int iconEdge=Math.max(Math.round(24*density),Math.min(Math.round(64*density),Math.round(edge*.6f)));
        int resource=UiTheme.fileIcon(context,category,extension);
        long placeholder=((long)resource<<32)|iconEdge;
        if(Long.valueOf(placeholder).equals(view.getTag(R.id.thumbnail_placeholder)))return;
        view.setTag(R.id.thumbnail_placeholder,placeholder);
        view.setImageTintList(null);
        if(category!=2&&category!=0){
            // A file without a picture of its own gets the shape and colour of its type.
            view.clearColorFilter();
            view.setImageDrawable(IconShape.of(view.getContext(),UiTheme.resolve(view.getContext()),resource,Math.min(edge*.8f,iconEdge*1.35f)/density));
            view.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            return;
        }
        Drawable icon=context.getDrawable(resource).mutate();
        android.graphics.drawable.LayerDrawable sized=new android.graphics.drawable.LayerDrawable(new Drawable[]{icon});
        sized.setLayerSize(0,iconEdge,iconEdge);
        view.setImageDrawable(sized);
        android.content.res.ColorStateList tint=UiTheme.displayGlyphTint(context,category);
        if(tint==null)view.clearColorFilter();
        else view.setColorFilter(tint.getDefaultColor(),android.graphics.PorterDuff.Mode.SRC_IN);
        view.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
    }
    void bindApp(ImageView view,String packageName){if(closed)return;watch(view);String key="app:"+packageName;boolean same=key.equals(view.getTag());view.setTag(key);
        bindings.put(view,new Request(key,null,128,false,false,true,false,packageName));Bitmap cached=ThumbnailStore.get(key);
        if(cached!=null)apply(view,cached,true);else if(!same){view.setTag(R.id.thumbnail_placeholder,null);view.setImageTintList(null);view.clearColorFilter();view.setImageDrawable(UiTheme.fileGlyph(context,9));view.setScaleType(ImageView.ScaleType.CENTER_INSIDE);}viewportChanged();}
    void clearBinding(ImageView view){view.setTag(null);view.clearColorFilter();if(bindings.remove(view)!=null)viewportChanged();}
    private static final class Watch implements android.view.View.OnAttachStateChangeListener,android.view.View.OnLayoutChangeListener {
        final WeakReference<ThumbnailLoader> owner;Watch(ThumbnailLoader loader){owner=new WeakReference<>(loader);}
        void changed(){ThumbnailLoader loader=owner.get();if(loader!=null)loader.viewportChanged();}
        public void onViewAttachedToWindow(android.view.View view){changed();}public void onViewDetachedFromWindow(android.view.View view){changed();}
        public void onLayoutChange(android.view.View view,int l,int t,int r,int b,int oldL,int oldT,int oldR,int oldB){changed();}
    }
    private void watch(ImageView view){Object previous=view.getTag(R.id.thumbnail_watch);if(previous instanceof Watch){Watch watch=(Watch)previous;if(watch.owner.get()==this)return;view.removeOnAttachStateChangeListener(watch);view.removeOnLayoutChangeListener(watch);}
        Watch watch=new Watch(this);view.setTag(R.id.thumbnail_watch,watch);view.addOnAttachStateChangeListener(watch);view.addOnLayoutChangeListener(watch);
    }
    void setFlinging(boolean flinging) {
        if (this.flinging == flinging) return;
        this.flinging = flinging;
        if (flinging) cancelJobs();
        else viewportChanged();
    }
    void viewportChanged(){if(closed||paused||flinging||scheduled)return;scheduled=true;main.post(dispatch);}
    private boolean visible(ImageView view,Request request){return view!=null&&request.key.equals(view.getTag())&&view.isAttachedToWindow()&&view.isShown()&&view.getGlobalVisibleRect(visibleBounds);}
    private void dispatchVisible(){
        scheduled=false;
        if(closed||paused||flinging)return;
        waitingForCapacity=false;
        java.util.LinkedHashMap<String,Request> wanted=new java.util.LinkedHashMap<>();
        long now=android.os.SystemClock.uptimeMillis();
        for(java.util.Map.Entry<ImageView,Request> item:bindings.entrySet()){ImageView view=item.getKey();Request request=item.getValue();
            if(view==null)continue;
            boolean displayed=view.getDrawable() instanceof android.graphics.drawable.BitmapDrawable;
            if(displayed&&!request.validate)continue;
            if(!visible(view,request))continue;
            if(!displayed){
                Bitmap cached=ThumbnailStore.get(request.key);
                if(cached!=null){apply(view,cached,request.fitted);displayed=true;}
            }
            if(displayed&&!request.validate)continue;
            Long failed=unavailable.get(request.key);if(failed==null||now-failed>3000)wanted.put(request.key,request);
        }
        java.util.Iterator<java.util.Map.Entry<String,Job>> iterator=jobs.entrySet().iterator();while(iterator.hasNext()){java.util.Map.Entry<String,Job> item=iterator.next();if(!wanted.containsKey(item.getKey())){item.getValue().cancel();workers.remove(item.getValue());iterator.remove();}}
        for(Request request:wanted.values()){
            if(jobs.containsKey(request.key))continue;
            Job job=new Job(request);
            jobs.put(request.key,job);
            try{workers.execute(job);}
            catch(java.util.concurrent.RejectedExecutionException full){
                jobs.remove(request.key);
                waitingForCapacity=true;
                break;
            }
        }
    }
    private final class Job implements Runnable {
        final Request request;volatile boolean cancelled;private Thread running;
        final android.os.CancellationSignal signal=new android.os.CancellationSignal();
        Job(Request request){this.request=request;}
        synchronized void cancel(){cancelled=true;if(running!=null)running.interrupt();signal.cancel();}
        private boolean stopped(){return cancelled||closed||Thread.currentThread().isInterrupted();}
        @Override public void run(){synchronized(this){if(cancelled||closed)return;running=Thread.currentThread();}
            Bitmap bitmap=null;boolean decoded=false,verified=false;
            try{if(stopped())return;
                String diskKey=null;
                if(request.entry==null)bitmap=ThumbnailStore.get(request.key);
                else{
                    // A replacement can preserve both length and the millisecond mtime.
                    // Validate once per visible binding, resume or content change hint.
                    try{
                        diskKey=request.key+":"+RootFileProvider.identity(android.system.Os.stat(request.entry.path()));
                    }catch(android.system.ErrnoException unavailable){
                        // Root and provider-only sources may still decode without direct stat access.
                    }
                    if(diskKey!=null){
                        bitmap=ThumbnailStore.verified(request.key,diskKey);
                        verified=bitmap!=null;
                    }
                    if(bitmap==null&&diskKey!=null&&!request.archive){
                        // A trim can cancel validation and drop the memory entry during stat.
                        if(stopped())return;
                        bitmap=ThumbnailStore.read(context,diskKey);
                        if(bitmap!=null)diskHits.incrementAndGet();
                    }
                }
                if(bitmap==null&&!stopped()){
                    sourceDecodes.incrementAndGet();decoded=true;
                    if(request.archive)bitmap=ArchiveAppIcon.load(context,request.entry,request.edge,request.root,signal);
                    else if(request.entry!=null)bitmap=decode(request.entry,request.edge,request.root,request.pdf,signal);
                    else bitmap=ArchiveAppIcon.bitmap(context.getPackageManager().getApplicationIcon(request.packageName),request.edge);
                }
                // A replacement hint can cancel a decoder while the native call is in flight.
                // A validation hit already lives in the cache. Re-inserting it can undo
                // a concurrent trim and evict a newer revision of the same path.
                if(bitmap!=null&&!verified&&!stopped())ThumbnailStore.put(request.key,bitmap,diskKey);
                if(stopped())return;Bitmap result=bitmap;
                main.post(()->finish(result));
                if(decoded&&bitmap!=null&&diskKey!=null&&!request.archive&&!stopped())ThumbnailStore.write(context,diskKey,bitmap);
            }catch(Exception|OutOfMemoryError failure){main.post(()->finish(null));}
            finally{synchronized(this){running=null;}}
        }
        private void finish(Bitmap result){
            if(closed||cancelled||jobs.get(request.key)!=this)return;
            jobs.remove(request.key);
            if(flinging)return;
            if(result==null){
                ThumbnailStore.forget(request.key);
                unavailable.put(request.key,android.os.SystemClock.uptimeMillis());
            }
            for(java.util.Map.Entry<ImageView,Request> item:bindings.entrySet()){
                ImageView view=item.getKey();
                Request bound=item.getValue();
                if(!request.key.equals(bound.key)||!visible(view,bound))continue;
                if(result!=null){
                    bound.validate=false;
                    // A verified memory hit already has the requested pixels and scale.
                    if(!(view.getDrawable() instanceof android.graphics.drawable.BitmapDrawable)
                            ||((android.graphics.drawable.BitmapDrawable)view.getDrawable()).getBitmap()!=result)
                        apply(view,result,bound.fitted);
                }else if(bound.entry!=null&&view.getDrawable() instanceof android.graphics.drawable.BitmapDrawable){
                    placeholder(view,FileTypes.category(bound.entry),FileSubtypes.extension(bound.entry),
                            bound.edge,context.getResources().getDisplayMetrics().density);
                }
            }
            // Refill in small batches rather than walking every binding for one free slot.
            if(waitingForCapacity && (jobs.isEmpty() || workers.getQueue().remainingCapacity()>=8))viewportChanged();
        }
    }
    private Bitmap decode(FileEntry entry, int edge, boolean allowRoot, boolean pdf) {
        return decode(entry,edge,allowRoot,pdf,new android.os.CancellationSignal());
    }
    private Bitmap decode(FileEntry entry,int edge,boolean allowRoot,boolean pdf,android.os.CancellationSignal signal){
        Bitmap provider=MediaThumbnails.load(context,entry,edge,allowRoot,signal);
        if(provider!=null)return provider;
        if(signal.isCanceled()||Thread.currentThread().isInterrupted())return null;
        try (ParcelFileDescriptor file = SafeFileAccess.openThumbnail(context, entry.path(), allowRoot)) {
            if (closed || Thread.currentThread().isInterrupted()) return null;
            String lower=entry.name.toLowerCase(java.util.Locale.ROOT);
            if(lower.endsWith(".svg")||lower.endsWith(".svgz")){
                android.graphics.Picture picture;
                try(ParcelFileDescriptor.AutoCloseInputStream input=new ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(file.getFileDescriptor()))){picture=SvgPreview.read(input).picture;}
                float scale=edge/(float)Math.max(picture.getWidth(),picture.getHeight());
                Bitmap bitmap=Bitmap.createBitmap(Math.max(1,Math.round(picture.getWidth()*scale)),Math.max(1,Math.round(picture.getHeight()*scale)),Bitmap.Config.ARGB_8888);
                android.graphics.Canvas canvas=new android.graphics.Canvas(bitmap);canvas.scale(scale,scale);canvas.drawPicture(picture);return bitmap;
            }
            if (pdf) {
                if (file.getStatSize() > FileViewerActivity.MAX_DOCUMENT_BYTES) return null;
                try (PdfRenderer renderer = new PdfRenderer(file)) {
                    if (renderer.getPageCount() == 0) return null;
                    try (PdfRenderer.Page page = renderer.openPage(0)) {
                        float scale = edge / (float) Math.max(page.getWidth(), page.getHeight());
                        Bitmap bitmap = Bitmap.createBitmap(Math.max(1, Math.round(page.getWidth() * scale)),
                                Math.max(1, Math.round(page.getHeight() * scale)), Bitmap.Config.ARGB_8888);
                        bitmap.eraseColor(android.graphics.Color.WHITE);bitmap.setHasAlpha(false);
                        try { page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY); return bitmap; }
                        catch (RuntimeException failure) { bitmap.recycle(); throw failure; }
                    }
                }
            }
            if (FileTypes.category(entry) == 7) {
                // API 26 cannot request a bounded-size video frame. Keep its video icon.
                if (Build.VERSION.SDK_INT < 27) return null;
                MediaMetadataRetriever video = new MediaMetadataRetriever();
                try {
                    video.setDataSource(file.getFileDescriptor());
                    Bitmap frame=video.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, edge, edge);
                    if(frame!=null)frame.setHasAlpha(false);return frame;
                } finally { video.release(); }
            }
            if(Build.VERSION.SDK_INT>=28){
                // Decode directly at the cell's size. The procfs path stays pinned by file.
                android.graphics.ImageDecoder.Source source=android.graphics.ImageDecoder.createSource(new java.io.File("/proc/self/fd/"+file.getFd()));
                return android.graphics.ImageDecoder.decodeBitmap(source,(decoder,info,ignored)->{
                    android.util.Size size=info.getSize();float scale=Math.min(1,edge/(float)Math.max(size.getWidth(),size.getHeight()));
                    decoder.setTargetSize(Math.max(1,Math.round(size.getWidth()*scale)),Math.max(1,Math.round(size.getHeight()*scale)));
                    decoder.setAllocator(android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE);
                    decoder.setMemorySizePolicy(android.graphics.ImageDecoder.MEMORY_POLICY_LOW_RAM);
                });
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inScaled = false;
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeFileDescriptor(file.getFileDescriptor(), null, options);
            if (options.outWidth <= 0 || options.outHeight <= 0) return null;
            int sample = 1;
            while (options.outWidth / sample > edge * 2 || options.outHeight / sample > edge * 2) sample *= 2;
            options.inSampleSize = sample;
            options.inJustDecodeBounds = false;
            options.inPreferredConfig = Bitmap.Config.RGB_565;
            int orientation = ImageOrientation.read(file);
            Os.lseek(file.getFileDescriptor(), 0, OsConstants.SEEK_SET);
            Bitmap bitmap = BitmapFactory.decodeFileDescriptor(file.getFileDescriptor(), null, options);
            if(bitmap!=null&&Math.max(bitmap.getWidth(),bitmap.getHeight())>edge){float scale=edge/(float)Math.max(bitmap.getWidth(),bitmap.getHeight());
                Bitmap fitted=Bitmap.createScaledBitmap(bitmap,Math.max(1,Math.round(bitmap.getWidth()*scale)),Math.max(1,Math.round(bitmap.getHeight()*scale)),true);
                if(fitted!=bitmap)bitmap.recycle();bitmap=fitted;}
            if (bitmap == null || orientation <= 1 || orientation > 8) return bitmap;
            Matrix transform = ZoomPreviewView.orientationMatrix(orientation);
            try {
                Bitmap oriented = Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), transform, true);
                if (oriented != bitmap) bitmap.recycle();
                return oriented;
            } catch (RuntimeException | OutOfMemoryError failure) { bitmap.recycle(); throw failure; }
        } catch (Exception | OutOfMemoryError | StackOverflowError unavailable) { return null; }
    }

    private static void apply(ImageView view,Bitmap bitmap,boolean fitted){view.setTag(R.id.thumbnail_placeholder,null);view.setImageTintList(null);view.clearColorFilter();view.setScaleType(fitted?ImageView.ScaleType.FIT_CENTER:ImageView.ScaleType.CENTER_CROP);view.setImageBitmap(bitmap);}
    void pause(){paused=true;cancelJobs();}
    void revalidate(java.util.Set<String> paths){
        for(Request request:bindings.values()){
            if(request.entry==null||!paths.contains(request.entry.path()))continue;
            request.validate=true;
            unavailable.remove(request.key);
            Job old=jobs.remove(request.key);
            if(old!=null){old.cancel();workers.remove(old);}
        }
        viewportChanged();
    }
    void resume(){
        paused=false;
        for(Request request:bindings.values())if(request.entry!=null)request.validate=true;
        viewportChanged();
    }
    private void cancelJobs(){main.removeCallbacksAndMessages(null);scheduled=false;waitingForCapacity=false;for(Job job:jobs.values())job.cancel();jobs.clear();workers.getQueue().clear();}
    void trim(){cancelJobs();ThumbnailStore.clearMemory();unavailable.clear();if(paused)for(ImageView view:bindings.keySet())if(view!=null)view.setImageDrawable(null);}
    int cachedBytes(){return closed?0:ThumbnailStore.bytes();}int cacheLimitBytes(){return ThumbnailStore.limit();}
    int queuedJobs(){return workers.getQueue().size();}int activeJobs(){return workers.getActiveCount();}
    int sourceDecodesForProbe(){return sourceDecodes.get();}int diskHitsForProbe(){return diskHits.get();}
    boolean isStopped(){return closed&&workers.isShutdown();}
    boolean awaitStopped(long millis)throws InterruptedException{return workers.awaitTermination(millis,TimeUnit.MILLISECONDS);}
    @Override public void close(){closed=true;cancelJobs();workers.shutdownNow();for(ImageView view:bindings.keySet())if(view!=null){Object tag=view.getTag(R.id.thumbnail_watch);if(tag instanceof Watch&&((Watch)tag).owner.get()==this){view.removeOnAttachStateChangeListener((Watch)tag);view.removeOnLayoutChangeListener((Watch)tag);view.setTag(R.id.thumbnail_watch,null);}}bindings.clear();unavailable.clear();}
}
