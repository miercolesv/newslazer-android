package org.newslazer.mobile;

import android.app.*;
import android.content.*;
import android.os.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;

/** Queue transitions are confined to main. Disk commits are ordered on STORE. */
public final class TransferService extends Service {
    private static final String CHANNEL="transfers";
    private static final int NOTICE=41;
    private static final String TIMEOUT_MESSAGE="Background time limit reached. Resume from Downloads.";
    private static final Handler MAIN=new Handler(Looper.getMainLooper());
    private static final ExecutorService STORE=Executors.newSingleThreadExecutor();
    private static final List<TransferQueue.Item> queue=new ArrayList<>();
    private static boolean loading,ready,committing,broken;
    private static Batch current;
    private static DownloadProgress downloadProgress;
    static String outcomeTitle="";
    static String message="";
    static Set<Nzb.Entry> completed=Collections.emptySet();
    static Runnable listener;
    private final ExecutorService executor=Executors.newSingleThreadExecutor();
    private Batch running;
    private boolean destroyed,timedOut;

    private static final class Batch {
        final String host,user,password;
        final int port;
        final TransferQueue.Item item;
        final List<Nzb.Entry> entries;
        final Future<?> stored;
        Set<Integer> skipped=Collections.emptySet();
        volatile boolean cancelled,drop;
        volatile Thread worker;
        Batch(String host,int port,String user,String password,Future<?> stored){
            this.host=host; this.port=port; this.user=user; this.password=password;
            this.stored=stored; item=queue.get(0); entries=item.entries;
        }
    }

    static boolean active(){return current!=null;}
    static int queued(){return broken?1:queue.size();}
    static boolean paused(){return !active() && !committing && !queue.isEmpty();}
    static int progressPercent(){return downloadProgress==null?-1:downloadProgress.percent;}
    static String currentFileName(){return downloadProgress==null?"":downloadProgress.fileName;}
    static void forgetCompleted(){
        completed=Collections.emptySet();
        if(!active() && !broken){
            outcomeTitle=queue.isEmpty()?"":"Downloads paused";
            message=queue.isEmpty()?"":"Sign in to resume.";
        }
    }

    private static File root(Context app){return new File(app.getNoBackupFilesDir(),"transfers");}
    static void restore(Context context){
        if(ready || loading)return;
        Context app=context.getApplicationContext();
        loading=true;
        STORE.execute(()->{
            try{
                File dir=root(app);
                List<TransferQueue.Item> items=TransferQueue.load(dir);
                removeOrphans(app,items);
                MAIN.post(()->{
                    loading=false; ready=true;
                    queue.addAll(items);
                    if(!items.isEmpty()){
                        outcomeTitle="Downloads paused";
                        update("Resume with the same account to continue.");
                    }
                });
            }catch(Exception e){
                MAIN.post(()->{
                    loading=false; ready=true; broken=true;
                    outcomeTitle="Queue unavailable";
                    update("Could not read the queue. Retry after restarting or discard the queue.");
                });
            }
        });
    }
    private static void removeOrphans(Context app,List<TransferQueue.Item> items){
        Set<String> keep=new HashSet<>();
        for(TransferQueue.Item item:items)keep.add(item.id);
        File[] children=root(app).listFiles();
        if(children==null)return;
        for(File child:children)if(child.isDirectory() && !keep.contains(child.getName())){
            DownloadPublisher.cleanup(app,child);
            clear(child);
        }
    }
    private static void available(){
        if(!ready || committing)throw new IllegalStateException("Updating the queue. Try again shortly.");
        if(broken)throw new IllegalStateException("Discard the unreadable queue before starting another download.");
    }
    private static Future<?> persist(Context context){
        Context app=context.getApplicationContext();
        List<TransferQueue.Item> snapshot=new ArrayList<>(queue);
        return STORE.submit(()->{TransferQueue.save(root(app),snapshot);return null;});
    }
    static void start(Context context,String host,int port,String user,String password,
                      List<Nzb.Entry> entries,String folder,boolean process,boolean onlyExtracted,boolean deferParity){
        available();
        if(!queue.isEmpty() && !queue.get(0).matches(host,port,user))
            throw new IllegalStateException("Resume or discard the other account’s queue first.");
        boolean startNow=queue.isEmpty();
        TransferQueue.Item item=new TransferQueue.Item(host,port,user,entries,folder,process,onlyExtracted,deferParity);
        queue.add(item);
        try{TransferQueue.validate(queue);}
        catch(IOException e){queue.remove(item);throw new IllegalStateException(reason(e));}
        Future<?> saved=persist(context);
        if(startNow){
            launch(context,new Batch(host,port,user,password,saved));
        }else{
            STORE.execute(()->{
                try{saved.get();}
                catch(Exception error){
                    MAIN.post(()->{
                        if(queue.contains(item) && !committing){
                            queue.remove(item);
                            update("Could not save queued download. Check free space.");
                        }
                    });
                }
            });
            if(listener!=null)listener.run();
        }
    }
    static void resume(Context context,String host,int port,String user,String password){
        available();
        if(!paused())return;
        if(!queue.get(0).matches(host,port,user))
            throw new IllegalStateException("Sign in to the account that started this queue.");
        launch(context,new Batch(host,port,user,password,persist(context)));
    }
    private static void launch(Context context,Batch batch){
        current=batch;
        completed=Collections.emptySet();
        try{
            context.startForegroundService(new Intent(context,TransferService.class));
            update("Preparing download…");
        }catch(RuntimeException failure){
            current=null;
            outcomeTitle="Downloads paused";
            update("Android prevented the download from starting. Tap Resume to try again.");
            throw new IllegalStateException(message,failure);
        }
    }
    static void discard(Context context){
        if(active() || committing || !ready)return;
        Context app=context.getApplicationContext();
        committing=true;
        update("Discarding queue…");
        STORE.execute(()->{
            try{
                TransferQueue.save(root(app),Collections.emptyList());
                removeOrphans(app,Collections.emptyList());
                MAIN.post(()->{
                    queue.clear(); broken=false; committing=false;
                    outcomeTitle="Queue cleared";
                    update("Saved downloads were kept.");
                });
            }catch(Exception e){
                MAIN.post(()->{committing=false;update("Could not clear the queue. Try again.");});
            }
        });
    }
    static void cancel(){requestStop(true);}
    static void pause(){requestStop(false);}
    private static void requestStop(boolean drop){
        if(current!=null && !current.cancelled && !committing){
            current.drop=drop;
            interrupt(current);
            update(drop?"Cancelling…":"Pausing…");
        }
    }
    private static void interrupt(Batch batch){
        batch.cancelled=true;
        Thread worker=batch.worker;
        if(worker!=null)worker.interrupt();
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
        if(running!=null)return START_NOT_STICKY;
        NotificationManager manager=getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL,"Downloads",NotificationManager.IMPORTANCE_LOW));
        manager.cancel(NOTICE+1);
        startForeground(NOTICE,notification("Preparing download…",true));
        begin(current);
        return START_NOT_STICKY;
    }
    private void begin(Batch batch){
        running=batch;
        executor.execute(()->execute(batch));
    }
    @Override public void onTimeout(int startId,int fgsType){
        timedOut=true;
        if(running!=null)interrupt(running);
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
        update(TIMEOUT_MESSAGE);
    }
    private void execute(Batch batch){
        batch.worker=Thread.currentThread();
        PowerManager.WakeLock wake=getSystemService(PowerManager.class)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"NewsLazer:transfer");
        String outcome;
        boolean success=false;
        try{
            check(batch);
            wake.acquire(6*60*60*1000L);
            batch.stored.get();
            check(batch);
            outcome=process(batch,new File(root(this),batch.item.id));
            success=true;
        }catch(Exception e){
            outcome=batch.cancelled?(batch.drop?"Download cancelled":"Tap Resume to continue.")
                :"Download paused. "+reason(e instanceof ExecutionException && e.getCause() instanceof Exception
                    ?(Exception)e.getCause():e);
        }finally{
            batch.worker=null;
            Thread.interrupted();
            if(wake.isHeld())wake.release();
        }
        final String result=outcome;
        final boolean done=success;
        MAIN.post(()->complete(batch,done,result));
    }
    private void complete(Batch batch,boolean success,String result){
        if(current!=batch)return;
        if(!success && !batch.drop){
            finish(batch,false,result);
            return;
        }
        committing=true;
        List<TransferQueue.Item> remaining=new ArrayList<>(queue.subList(1,queue.size()));
        Context app=getApplicationContext();
        STORE.execute(()->{
            try{
                TransferQueue.save(root(app),remaining);
            }catch(Exception e){
                MAIN.post(()->{
                    committing=false;
                    batch.drop=false;
                    finish(batch,false,"Could not update the queue. Free space and resume.");
                });
                return;
            }
            File work=new File(root(app),batch.item.id);
            if(!success)DownloadPublisher.cleanup(app,work);
            clear(work);
            MAIN.post(()->{
                queue.remove(0);
                committing=false;
                finish(batch,success,result);
            });
        });
    }
    private void finish(Batch batch,boolean success,String result){
        if(current!=batch)return;
        if(success){
            Set<Nzb.Entry> saved=new HashSet<>(batch.entries);
            for(int index:batch.skipped)saved.remove(batch.entries.get(index));
            completed=Collections.unmodifiableSet(saved);
        }
        running=null;
        current=null;
        if(timedOut)result=TIMEOUT_MESSAGE;
        outcomeTitle=success?"Download complete":batch.drop?"Download cancelled":"Downloads paused";
        update(result);
        if(destroyed || timedOut)return;
        if((success || batch.drop) && !queue.isEmpty()){
            current=new Batch(batch.host,batch.port,batch.user,batch.password,persist(this));
            update("Preparing next download…");
            begin(current);
            return;
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
        getSystemService(NotificationManager.class).notify(NOTICE+1,notification(result,false));
        stopSelf();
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
    private void report(Batch batch,String text)throws IOException{
        check(batch);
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
        void track(int index,String fileName,int done)throws IOException{
            check(batch);
            int percent=totalSegments==0?-1:(int)(done*100L/totalSegments);
            progress=new DownloadProgress("File "+(index+1)+" of "+batch.entries.size()
                +" · "+done+"/"+totalSegments+" parts",fileName,Math.min(percent,99));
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
        OutputPlan plan=OutputPlan.load(work);
        if(plan==null)plan=prepare(batch,work);
        for(int index:plan.skipped)
            if(index<0 || index>=batch.entries.size())throw new IOException("Invalid download plan.");
        batch.skipped=plan.skipped;
        // The atomic plan owns all remaining private files, even after a process restart.
        clear(new File(work,"parts"));
        report(batch,"Saving to "+DownloadPublisher.path(batch.item.folder)+"…");
        DownloadPublisher publisher=new DownloadPublisher(this,work,batch.item.folder);
        for(OutputPlan.Entry entry:plan.files){
            check(batch);
            File file=new File(work,entry.key);
            if(file.isFile() && file.length()==entry.size){
                publisher.publish(file,entry.key);
                file.delete();
            }else if(!publisher.isPublished(entry.key,entry.size)){
                throw new IOException("An output file is missing. Discard this queue and retry.");
            }
        }
        return plan.summary;
    }

    private OutputPlan prepare(Batch batch,File work)throws IOException{
        File input=new File(work,"incoming"), output=new File(work,"extracted");
        // Keep verified input ranges in place. Extraction can be repeated after interruption.
        clear(output);
        if((!input.mkdirs() && !input.isDirectory()) || !output.mkdir())throw new IOException("Cannot create temporary storage.");
        Set<String> verified=new HashSet<>();
        BatchDownload download;
        String stats;
        try(NntpPool pool=new NntpPool(batch.host,batch.port,batch.user,batch.password,NntpPool.MAX_CONNECTIONS)){
            Meter meter=new Meter(batch,pool);
            meter.track(0,FileLabels.display(batch.entries.get(0).name,"",1),0);
            MAIN.post(meter);
            try(BatchDownload task=new BatchDownload(work,batch.entries,pool,meter::track)){
                download=task;
                task.receive(batch.item.deferParity,verified);
                stats=rate(pool.bytesReceived(),SystemClock.elapsedRealtime()-meter.start)+" average, "+pool.statistics()+".";
            }finally{
                MAIN.post(()->MAIN.removeCallbacks(meter));
            }
        }
        int repaired=0, extracted=0;
        String warning="";
        if(batch.item.process && verified.isEmpty()){
            report(batch,"Checking PAR2 recovery data…");
            try{repaired=Par2.repair(input,verified);}
            catch(IOException e){
                check(batch);
                if(!download.incomplete.isEmpty())throw e;
                warning=" PAR2 check failed. "+reason(e);
            }
        }
        if(!verified.containsAll(download.incomplete))
            throw new IOException("Missing or corrupt parts. Retry with all PAR2 files or choose another release.");
        if(batch.item.process && warning.isEmpty()){
            report(batch,"Extracting archives…");
            try{extracted+=Archives.extract(input,output);}
            catch(IOException e){warning+=" "+reason(e);}
            check(batch);
            try{extracted+=Packed.extract(input,output);}
            catch(IOException e){warning+=" "+reason(e);}
        }
        check(batch);
        boolean extractedOnly=batch.item.onlyExtracted && extracted>0 && warning.isEmpty();
        List<String> keys=new ArrayList<>();
        for(File folder:new File[]{input,output}){
            if(extractedOnly && folder.equals(input))continue;
            File[] files=folder.listFiles();
            if(files==null)throw new IOException("Cannot read staged files.");
            for(File file:files){
                check(batch);
                if(!file.isFile() || (folder.equals(input) && download.badParity.contains(file.getName())))continue;
                keys.add(folder.getName()+"/"+file.getName());
            }
        }
        if(keys.isEmpty())throw new IOException("No complete files.");
        if(!download.skipped.isEmpty())warning+=" Skipped "+download.skipped.size()+" PAR2 volumes.";
        String summary="Saved "+keys.size()+" to "+DownloadPublisher.path(batch.item.folder)+" · "+repaired+" repaired, "
            +extracted+" extracted."+warning+" "+stats;
        OutputPlan plan=OutputPlan.commit(work,keys,summary,download.skipped);
        if(extractedOnly)clear(input);
        return plan;
    }
    @Override public void onDestroy(){
        destroyed=true;
        if(running!=null)interrupt(running);
        executor.shutdown();
        super.onDestroy();
    }
}
