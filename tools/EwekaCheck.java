package org.newslazer.mobile;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import javax.net.ssl.SSLException;

/** Single-account diagnostic, with a fixed provider and no logging of network content. */
public final class EwekaCheck {
    private static String stage = "Setup";
    private static int failures;
    private static final String HOST = "news.eweka.nl";

    public static void main(String[] args) {
        try {
            if ("offline".equals(args[0])) {
                offline();
                return;
            }
            String user;
            char[] password;
            if ("stdin".equals(args[0])) {
                try(BufferedReader input=new BufferedReader(new InputStreamReader(System.in,StandardCharsets.UTF_8))){
                    user=input.readLine().trim();
                    password=input.readLine().toCharArray();
                }
            } else if ("file".equals(args[0])) {
                Path path = Paths.get(args[3]);
                if (!Files.isRegularFile(path) || Files.size(path)>8192) {
                    System.out.println("FAIL Create eweka.local.txt with the username and password on separate lines.");
                    System.exit(1);
                }
                List<String> lines = Files.readAllLines(path,StandardCharsets.UTF_8);
                if (lines.size()!=2) throw new IOException();
                user = lines.get(0).replace("\uFEFF","").trim();
                password = lines.get(1).toCharArray();
            } else {
                Console console = System.console();
                if (console==null) {
                    System.out.println("FAIL Open a regular PowerShell terminal to use the password prompt.");
                    System.exit(1);
                }
                user = console.readLine("Eweka username: ").trim();
                password = console.readPassword("Eweka password (hidden): ");
            }
            if (user.isEmpty() || password==null || password.length==0 ||
                    user.equals("YOUR_USERNAME") || "YOUR_PASSWORD".equals(new String(password))) {
                System.out.println("FAIL Enter both credentials before testing.");
                System.exit(1);
            }
            stage = "TLS and login";
            System.out.println("Connecting to "+HOST+" on port "+args[1]+" using TLS.");
            try (Nntp client = new Nntp(HOST,Integer.parseInt(args[1]),user,new String(password))) {
                System.out.println("PASS TLS and login");
                checks(client,args[2]);
                if(args.length>4){
                    stage="NZB parsing";
                    List<Nzb.Entry> entries;
                    try(InputStream input=Files.newInputStream(Paths.get(args[4]))){
                        entries=Nzb.parse(input);
                    }
                    client.close();
                    stage="Independent NZB connection";
                    if(args.length>5 && "full".equals(args[5])){
                        int limit=Integer.parseInt(args[6]);
                        try(NntpPool pool=new NntpPool(HOST,Integer.parseInt(args[1]),user,new String(password),limit)){
                            full(pool,entries,limit);
                        }
                    }else try(Nntp binary=new Nntp(HOST,Integer.parseInt(args[1]),user,new String(password))){
                        segment(binary,entries.get(0).segments.get(0));
                    }
                }else System.out.println("SKIP Binary download. Supply -Nzb with a local test NZB to check one segment.");
            } finally { Arrays.fill(password,'\0'); }
        } catch(Exception error) { fail(error); }
        if (failures>0) System.exit(1);
    }

    private static void checks(Nntp client,String group) {
        stage = "Newsgroup search";
        try {
            List<String> groups=client.groups(group);
            if(!groups.contains(group)) throw new IOException();
            System.out.println("PASS Newsgroup search");
        } catch(Exception e) { fail(e); }
        stage = "Article headers";
        try {
            List<Nntp.Article> articles=client.articles(group,50);
            if(articles.isEmpty()) throw new IOException();
            System.out.println("PASS Article headers ("+articles.size()+", "+client.overviewStatus()+")");
            stage = "Text article download";
            String body=client.body(group,articles.get(0).number);
            if(body.isEmpty())throw new IOException();
            System.out.println("PASS Text article download ("+body.length()+" characters, discarded)");
        } catch(Exception e) {
            if(stage.equals("Article headers"))stage+=" ("+client.overviewStatus()+")";
            fail(e);
        }
    }

    private static void segment(Nntp client,String id)throws IOException {
        stage="First NZB segment and yEnc decoding";
        Yenc decoder=new Yenc(new OutputStream(){
            @Override public void write(int b) {}
            @Override public void write(byte[] b,int offset,int len) {}
        });
        client.binary(id,decoder);
        decoder.finish();
        System.out.println("PASS NZB segment decoded ("+(decoder.end()-decoder.begin()+1)+" bytes, discarded)");
    }

    private static void full(Staging.Fetch fetch,List<Nzb.Entry> entries,int limit)throws Exception {
        int total=0;
        for(Nzb.Entry item:entries)total+=item.segments.size();
        System.out.println("FULL "+entries.size()+" files, "+total+" segments. Temporary copies will be discarded.");
        stage="Create temporary workspace";
        Path base=Paths.get(EwekaCheck.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path work=Files.createDirectory(base.resolve("batch-"+Long.toHexString(System.nanoTime())));
        try {
            File input=Files.createDirectory(work.resolve("input")).toFile();
            File output=Files.createDirectory(work.resolve("output")).toFile();
            Set<String> incomplete=new HashSet<>(), verified=new HashSet<>();
            int i=0;
            long start=System.nanoTime(), bytes=0;
            System.out.println("Connection limit "+limit);
            for(Nzb.Entry item:entries){
                String label="File "+(++i)+"/"+entries.size();
                int count=item.segments.size();
                stage=label+" segment 1/"+count;
                Staging.Result result=Staging.receiveFile(input,item,fetch,n->{
                    if(n==count || n%10==0)System.out.println("PROGRESS "+label+" processed "+n+"/"+count);
                    if(n<count)stage=label+" segment "+(n+1)+"/"+count;
                },limit);
                if(result.complete)bytes+=result.file.length();
                if(result.complete)System.out.println("PASS "+label+" assembled ("+result.file.length()+" bytes)");
                else {
                    incomplete.add(result.file==null?item.name:result.file.getName());
                    System.out.println("WARN "+label+" incomplete or corrupt, checking recovery data");
                }
            }
            double elapsed=(System.nanoTime()-start)/1e9;
            System.out.printf(Locale.ROOT,"Transfer %.2f seconds, %.2f MB/s of complete files%n",elapsed,bytes/1e6/elapsed);
            stage="PAR2 verification and recovery";
            int repaired=Par2.repair(input,verified);
            if(verified.isEmpty())System.out.println("SKIP No usable PAR2 set");
            else System.out.println("PASS PAR2 verified "+verified.size()+" files, repaired "+repaired);
            stage="Unrecovered missing or corrupt data";
            if(!verified.containsAll(incomplete))throw new IOException();
            System.out.println("PASS Full NZB assembly ("+entries.size()+" files, "+total+" segments processed)");
            stage="ZIP, GZIP or TAR extraction";
            int extracted=Archives.extract(input,output);
            stage="7z or stored RAR extraction";
            extracted+=Packed.extract(input,output);
            if(extracted>0)System.out.println("PASS Extracted "+extracted+" files");
            else System.out.println("SKIP No recognized archive produced files");
        } finally {
            String previous=stage;
            stage="Temporary file cleanup";
            Files.walkFileTree(work,new SimpleFileVisitor<Path>(){
                @Override public FileVisitResult visitFile(Path file,java.nio.file.attribute.BasicFileAttributes attrs)throws IOException{
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult postVisitDirectory(Path dir,IOException error)throws IOException{
                    if(error!=null)throw error;
                    Files.delete(dir);
                    return FileVisitResult.CONTINUE;
                }
            });
            System.out.println("PASS Temporary files discarded");
            stage=previous;
        }
    }

    private static void fail(Exception e) {
        failures++;
        String reason="No usable response";
        if(e instanceof UnknownHostException)reason="DNS lookup failed";
        else if(e instanceof SSLException)reason="TLS verification or negotiation failed";
        else if(e instanceof SocketTimeoutException)reason="Connection timed out";
        else if(e instanceof ConnectException)reason="Cannot connect to server";
        else if(e instanceof Nntp.ArticleUnavailableException)reason="Article unavailable";
        else if("Compressed RAR is unsupported.".equals(e.getMessage()) ||
                "Encrypted RAR is unsupported.".equals(e.getMessage()))reason=e.getMessage();
        else if(e instanceof FileSystemException)reason="Check temporary disk space and file permissions";
        else if(e.getMessage()!=null && e.getMessage().matches("[A-Za-z -]+ failed \\(NNTP [0-9]{3}\\)\\."))
            reason=e.getMessage();
        System.out.println("FAIL "+stage+" - "+reason);
    }

    private static void offline()throws Exception {
        System.out.println("Offline simulation only. No account or network used.");
        String script="200 test\r\n381 continue\r\n281 accepted\r\n215 list\r\nalt.test 1 1 y\r\n.\r\n"
            +"211 1 1 1 alt.test\r\n224 overview\r\n1\tsubject\tfrom\tdate\t<1@example.org>\t\t3\t1\r\n.\r\n"
            +"222 body\r\nabc\r\n.\r\n222 body\r\n=ybegin line=128 size=3 name=test.bin\r\n..AB\r\n=yend size=3\r\n.\r\n";
        ByteArrayOutputStream commands=new ByteArrayOutputStream();
        try(Nntp client=new Nntp(commands,new ByteArrayInputStream(script.getBytes(StandardCharsets.US_ASCII)),
                                  commands,"fixture","fixture")){
            checks(client,"alt.test");
            segment(client,"1@example.org");
        }
        String parts="200 ready\r\n222 body\r\n=ybegin part=1 total=2 line=128 size=6 name=example.bin\r\n"
                +"=ypart begin=1 end=3\r\nklm\r\n=yend size=3 part=1\r\n.\r\n"
                +"222 body\r\n=ybegin part=2 total=2 line=128 size=6 name=example.bin\r\n"
                +"=ypart begin=4 end=6\r\nnop\r\n=yend size=3 part=2 crc32=bb76fe69\r\n.\r\n";
        try(Nntp client=new Nntp(commands,new ByteArrayInputStream(parts.getBytes(StandardCharsets.US_ASCII)),
                commands,"","")){
            full(client::binary,Collections.singletonList(Nzb.fromHeaders("example.bin",Arrays.asList("a@test","b@test"))),1);
        }
        if(failures!=0)throw new IOException();
        System.out.println("PASS Offline simulation");
    }
}
