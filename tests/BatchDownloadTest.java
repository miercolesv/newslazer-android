package org.newslazer.mobile;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public final class BatchDownloadTest {
    public static void main(String[] args) throws Exception {
        File root=Files.createTempDirectory("batch-test").toFile();
        try {
            File incoming=new File(root,"incoming");
            assert incoming.mkdir();
            List<Nzb.Entry> entries=new ArrayList<>();
            for(int i=0;i<24;i++)entries.add(Nzb.fromHeaders("file"+i+".bin",Collections.singletonList(i+"@test")));
            AtomicInteger active=new AtomicInteger(), peak=new AtomicInteger(), count=new AtomicInteger();
            CountDownLatch first=new CountDownLatch(NntpPool.MAX_CONNECTIONS);
            Staging.Fetch fetch=(id,sink)->{
                int now=active.incrementAndGet();
                peak.accumulateAndGet(now,Math::max);
                first.countDown();
                try {
                    if(!first.await(5,TimeUnit.SECONDS))throw new IOException("Idle segment workers");
                    String name="file"+id.substring(0,id.indexOf('@'))+".bin";
                    String article="=ybegin line=128 size=3 name="+name+"\r\nABC\r\n=yend size=3\r\n";
                    sink.write(article.getBytes(StandardCharsets.US_ASCII));
                } catch(InterruptedException stopped){throw new InterruptedIOException();}
                finally{active.decrementAndGet();}
            };
            BatchDownload.Progress progress=(i,name,n)->{assert count.incrementAndGet()==n;};
            try(BatchDownload task=new BatchDownload(root,entries,fetch,progress)){
                task.receive(false,new HashSet<>());
                assert task.incomplete.isEmpty();
                assert peak.get()==NntpPool.MAX_CONNECTIONS;
                assert count.get()==entries.size();
            }
            // An interrupted repair left an unjournaled file. Never publish it after restart.
            File orphan = new File(incoming, "repair.tmp");
            assert orphan.createNewFile();
            count.set(0);
            try(BatchDownload retry=new BatchDownload(root,entries,(id,out)->{
                throw new AssertionError("Re-fetched verified "+id);
            },progress)){
                retry.receive(false,new HashSet<>());
                assert count.get()==entries.size();
                assert !orphan.exists();
                for(Nzb.Entry entry:entries)
                    assert Arrays.equals(Files.readAllBytes(new File(incoming,entry.name).toPath()),new byte[]{23,24,25});
            }
            System.out.println("Batch concurrency and restart tests passed.");
        }finally{clear(root);}
    }

    private static void clear(File file)throws IOException{
        if(file.isDirectory())for(File child:Objects.requireNonNull(file.listFiles()))clear(child);
        Files.delete(file.toPath());
    }
}
