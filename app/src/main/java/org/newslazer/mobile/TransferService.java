package org.newslazer.mobile;

import android.app.*;
import android.content.*;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;

/** One foreground batch, independent of the lifetime of the screen that started it. */
public final class TransferService extends Service {
    private static final String CHANNEL="transfers";
    private static final int NOTICE=41;
    private static final Handler MAIN=new Handler(Looper.getMainLooper());
    private static Batch current;
    private static DownloadProgress downloadProgress;
    static String outcomeTitle="";
    static String message="";
    static Set<Nzb.Entry> completed=Collections.emptySet();
    static Runnable listener;
    private final ExecutorService executor=Executors.newSingleThreadExecutor();
    private Future<?> future;
    private long lastUpdate;

    private static final class Batch {
        final String host,user,password;
        final int port;
        final List<Nzb.Entry> entries;
        final boolean process;
        final Set<Nzb.Entry> skipped=new HashSet<>();
        volatile boolean cancelled;
        volatile Thread worker;
        Batch(String host,int port,String user,String password,List<Nzb.Entry> entries,boolean process){
            this.host=host; this.port=port; this.user=user; this.password=password;
            this.entries=new ArrayList<>(entries); this.process=process;
        }
    }

    static boolean active(){return current!=null;}
    static int progressPercent(){return downloadProgress==null?-1:downloadProgress.percent;}
    static String currentFileName(){return downloadProgress==null?"":downloadProgress.fileName;}

    static void start(Context context,String host,int port,String user,String password,
                      List<Nzb.Entry> entries,boolean process){
        if(active())throw new IllegalStateException("A download is already running.");
        current=new Batch(host,port,user,password,entries,process);
        completed=Collections.emptySet();
        try{
            context.startForegroundService(new Intent(context,TransferService.class));
            update("Preparing download…");
        }catch(RuntimeException failure){
            current=null;
            throw failure;
        }
    }
    static void cancel(){
        if(current!=null){
            current.cancelled=true;
            Thread worker=current.worker;
            if(worker!=null)worker.interrupt();
            update("Cancelling…");
        }
    }
    private static void update(String text){
        update(text,null);
    }
    private static void update(String text,DownloadProgress progress){
        message=text;
        downloadProgress=progress;
        if(listener!=null)listener.run();
    }

    private Notification notification(String text,boolean running){
        PendingIntent open=PendingIntent.getActivity(this,0,
            new Intent(this,MainActivity.class).setAction("SHOW_DOWNLOADS")
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP|Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder builder=new Notification.Builder(this,CHANNEL)
            .setSmallIcon(running?android.R.drawable.stat_sys_download:android.R.drawable.stat_sys_download_done)
            .setContentTitle("NewsLazer Mobile").setContentText(text)
            .setStyle(new Notification.BigTextStyle().bigText(text))
            .setOnlyAlertOnce(true).setOngoing(running).setAutoCancel(!running).setContentIntent(open);
        if(running)builder.addAction(new Notification.Action.Builder(
            android.R.drawable.ic_menu_close_clear_cancel,"Cancel",
            PendingIntent.getService(this,1,new Intent(this,TransferService.class).setAction("CANCEL"),
                PendingIntent.FLAG_IMMUTABLE)).build());
        return builder.build();
    }
    @Override public IBinder onBind(Intent intent){return null;}
    @Override public int onStartCommand(Intent intent,int flags,int startId){
        if(intent!=null && "CANCEL".equals(intent.getAction())){
            cancel();
            if(current==null)stopSelf();
            return START_NOT_STICKY;
        }
        if(current==null){stopSelf();return START_NOT_STICKY;}
        if(future!=null)return START_NOT_STICKY;
        NotificationManager manager=getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL,"Downloads",NotificationManager.IMPORTANCE_LOW));
        manager.cancel(NOTICE+1);
        startForeground(NOTICE,notification("Preparing download…",true));
        Batch batch=current;
        future=executor.submit(()->execute(batch));
        return START_NOT_STICKY;
    }
    private void execute(Batch batch){
        batch.worker=Thread.currentThread();
        PowerManager.WakeLock wake=getSystemService(PowerManager.class)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"NewsLazer:transfer");
        File work=new File(getFilesDir(),"transfer");
        String outcome;
        boolean success=false;
        try{
            wake.acquire(6*60*60*1000L);
            clear(work);
            outcome=process(batch,work);
            success=true;
        }catch(Exception e){
            outcome=batch.cancelled?"Download cancelled":"Download stopped. "+reason(e);
        }finally{
            batch.worker=null;
            Thread.interrupted();
            clear(work);
            if(wake.isHeld())wake.release();
        }
        final String result=outcome;
        final boolean done=success;
        MAIN.post(()->{
            if(current!=batch)return;
            if(done){
                completed=new HashSet<>(batch.entries);
                completed.removeAll(batch.skipped);
            }
            outcomeTitle=done?"Download complete":batch.cancelled?"Download cancelled":"Download failed";
            current=null; future=null;
            stopForeground(STOP_FOREGROUND_REMOVE);
            getSystemService(NotificationManager.class).notify(NOTICE+1,notification(result,false));
            update(result);
            stopSelf();
        });
    }
    private static String reason(Exception e){
        String text=e.getMessage();
        if(text==null)return e.getClass().getSimpleName();
        return text.substring(0,Math.min(text.length(),180));
    }
    private static void clear(File dir){
        File[] children=dir.listFiles();
        if(children!=null)for(File file:children){
            if(file.isDirectory())clear(file);else file.delete();
        }
        dir.delete();
    }
    private static void check(Batch batch)throws InterruptedIOException{
        if(batch.cancelled || Thread.currentThread().isInterrupted())throw new InterruptedIOException();
    }
    private void report(Batch batch,String text,boolean force)throws IOException{
        check(batch);
        long now=SystemClock.elapsedRealtime();
        if(!force && now-lastUpdate<650)return;
        lastUpdate=now;
        MAIN.post(()->{
            if(current==batch && !batch.cancelled){
                update(text);
                getSystemService(NotificationManager.class).notify(NOTICE,notification(text,true));
            }
        });
    }

    private static String rate(long bytes,long millis){
        double kbps=bytes/(double)Math.max(1,millis);
        return kbps>=1000?String.format(Locale.ROOT,"%.2f MB/s",kbps/1000):
            String.format(Locale.ROOT,"%.0f kB/s",kbps);
    }

    private static final class DownloadProgress {
        final String label, fileName;
        final int percent;
        DownloadProgress(String label,String fileName,int percent){
            this.label=label;
            this.fileName=fileName;
            this.percent=percent;
        }
    }

    private final class Meter implements Runnable {
        final Batch batch;
        final NntpPool pool;
        final long totalSegments;
        final long start=SystemClock.elapsedRealtime();
        long last=start, bytes;
        volatile DownloadProgress progress;
        Meter(Batch batch,NntpPool pool){
            this.batch=batch;
            this.pool=pool;
            long total=0;
            for(Nzb.Entry entry:batch.entries)total+=entry.segments.size();
            totalSegments=total;
        }
        void track(Nzb.Entry entry,String displayName,String prefix,long previousSegments,int done){
            int percent=totalSegments==0?-1:(int)((previousSegments+done)*100/totalSegments);
            String label=prefix+" · "+done+"/"+entry.segments.size();
            progress=new DownloadProgress(label,displayName,Math.min(percent,99));
        }
        public void run(){
            if(current!=batch || batch.cancelled)return;
            long now=SystemClock.elapsedRealtime(), total=pool.bytesReceived();
            DownloadProgress snapshot=progress;
            String label=snapshot.label+" · "+rate(total-bytes,now-last)+" · "+pool.active()+" active";
            last=now;
            bytes=total;
            update(label,snapshot);
            getSystemService(NotificationManager.class).notify(NOTICE,notification(label,true));
            MAIN.postDelayed(this,1000);
        }
    }

    private String process(Batch batch,File work)throws IOException{
        File input=new File(work,"incoming"), output=new File(work,"extracted");
        if(!input.mkdirs() || !output.mkdir())throw new IOException("Cannot create temporary storage.");
        Set<String> incomplete=new HashSet<>();
        Set<String> incompleteParity=new HashSet<>();
        int index=0;
        int connections=NntpPool.MAX_CONNECTIONS;
        String stats;
        try(NntpPool pool=new NntpPool(batch.host,batch.port,batch.user,batch.password,connections)){
            Meter meter=new Meter(batch,pool);
            long processedSegments=0;
            try{
              for(Nzb.Entry item:batch.entries){
                String prefix="File "+(++index)+" of "+batch.entries.size();
                String displayName=FileLabels.display(item.name,"",index);
                long previousSegments=processedSegments;
                meter.track(item,displayName,prefix,previousSegments,0);
                if(index==1)MAIN.post(meter);
                Staging.Result result=Staging.receiveFile(input,item,pool,n->{
                    check(batch);
                    meter.track(item,displayName,prefix,previousSegments,n);
                },connections);
                check(batch);
                processedSegments+=item.segments.size();
                if(!result.complete){
                    String name=result.file==null?item.name:result.file.getName();
                    if(name.toLowerCase(Locale.ROOT).endsWith(".par2")){
                        incompleteParity.add(name);
                        batch.skipped.add(item);
                    }
                    else incomplete.add(name);
                }
              }
              stats=rate(pool.bytesReceived(),SystemClock.elapsedRealtime()-meter.start)+" average, "+pool.statistics()+".";
            }finally{
                MAIN.post(()->MAIN.removeCallbacks(meter));
            }
        }
        Set<String> verified=new HashSet<>();
        int repaired=0, extracted=0;
        String warning="";
        if(batch.process){
            report(batch,"Checking PAR2 recovery data…",true);
            try{repaired=Par2.repair(input,verified);}
            catch(IOException e){
                if(!incomplete.isEmpty())throw e;
                warning=" PAR2 check failed. "+reason(e);
            }
        }
        if(!verified.containsAll(incomplete))
            throw new IOException("Missing or corrupt parts. Nothing was saved. Retry with all PAR2 files or choose another release.");
        if(batch.process && warning.isEmpty()){
            report(batch,"Extracting archives…",true);
            try{extracted+=Archives.extract(input,output);}
            catch(IOException e){warning+=" "+reason(e);}
            check(batch);
            try{extracted+=Packed.extract(input,output);}
            catch(IOException e){warning+=" "+reason(e);}
        }
        report(batch,"Saving to Downloads / NewsLazer…",true);
        int published=0;
        for(File folder:new File[]{input,output}){
            File[] files=folder.listFiles();
            if(files==null)throw new IOException("Cannot read staged files.");
            for(File file:files){
                check(batch);
                if(!file.isFile() || (folder.equals(input) && incompleteParity.contains(file.getName())))continue;
                publish(batch,file);
                published++;
            }
        }
        if(published==0)throw new IOException("No complete files.");
        if(!incompleteParity.isEmpty())warning+=" Skipped "+incompleteParity.size()+" incomplete PAR2 volumes.";
        return "Saved "+published+" to Downloads / NewsLazer. "+repaired+" repaired, "+extracted+" extracted."+warning+" "+stats;
    }

    private void publish(Batch batch,File file)throws IOException{
        ContentResolver resolver=getContentResolver();
        ContentValues values=new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME,file.getName());
        values.put(MediaStore.MediaColumns.RELATIVE_PATH,Environment.DIRECTORY_DOWNLOADS+"/NewsLazer/");
        values.put(MediaStore.MediaColumns.IS_PENDING,1);
        Uri uri=resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,values);
        if(uri==null)throw new IOException("Cannot create download.");
        boolean published=false;
        try{
            try(InputStream in=new FileInputStream(file);OutputStream out=resolver.openOutputStream(uri)){
                if(out==null)throw new IOException("Cannot write download.");
                byte[] buffer=new byte[128*1024];
                int n;
                while((n=in.read(buffer))!=-1){check(batch);out.write(buffer,0,n);}
            }
            check(batch);
            values.clear(); values.put(MediaStore.MediaColumns.IS_PENDING,0);
            if(resolver.update(uri,values,null,null)!=1)throw new IOException("Could not publish download.");
            published=true;
        }finally{
            if(!published)resolver.delete(uri,null,null);
        }
    }
    @Override public void onDestroy(){
        if(future!=null){cancel();future.cancel(true);current=null;}
        executor.shutdownNow();
        super.onDestroy();
    }
}
