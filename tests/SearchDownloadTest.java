package org.newslazer.mobile;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/** A header search and a second download connection, through to extracted bytes. */
public final class SearchDownloadTest {
    private static Nntp session(byte[] wire, ByteArrayOutputStream commands) throws IOException {
        return new Nntp(commands, new ByteArrayInputStream(wire), commands, "", "");
    }

    public static void main(String[] args) throws Exception {
        byte[] expected = new byte[512];
        for (int i=0;i<expected.length;i++) expected[i]=(byte)i;
        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(archive)) {
            zip.putNextEntry(new ZipEntry("folder/test.bin"));
            zip.write(expected);
            zip.closeEntry();
        }
        byte[] data = archive.toByteArray();
        String headers = "200 test\r\n211 1 1 1 alt.test\r\n224 Overview\r\n"
            + "1\tDemo \"test.zip\" yEnc (1/1)\tAlice\tSat, 12 Dec 2026 10:00:00 +0000\t<test@local>\t\t512\t10\r\n.\r\n";
        Nzb.Entry entry;
        try (Nntp client = session(headers.getBytes(StandardCharsets.US_ASCII),new ByteArrayOutputStream())) {
            entry = HeaderSearch.search(client,Collections.singletonList("alt.test"),"Demo").get(0);
        }
        StringBuilder wire = new StringBuilder("200 test\r\n222 body\r\n=ybegin line=128 size=")
            .append(data.length).append(" name=test.zip\r\n");
        CRC32 crc=new CRC32();
        crc.update(data);
        for(int i=0;i<data.length;i++){
            int b=(data[i]+42)&255;
            if(b==0 || b==10 || b==13 || b==61){
                wire.append('=');
                b=(b+64)&255;
            }else if(b==46 && i%64==0)wire.append('.');
            wire.append((char)b);
            if(i%64==63 || i==data.length-1)wire.append("\r\n");
        }
        wire.append("=yend size=").append(data.length).append(" crc32=")
            .append(String.format(Locale.ROOT,"%08x",crc.getValue())).append("\r\n.\r\n");
        Path root=Files.createDirectory(Paths.get("build","workflow-"+System.nanoTime()));
        Path input=Files.createDirectory(root.resolve("input")), output=Files.createDirectory(root.resolve("output"));
        ByteArrayOutputStream request = new ByteArrayOutputStream();
        try (Nntp client=session(wire.toString().getBytes(StandardCharsets.ISO_8859_1),request)) {
            Staging.Result result=Staging.receiveFile(input.toFile(),entry,client::binary,n->{});
            assert request.toString("US-ASCII").equals("BODY <test@local>\r\n");
            assert result.complete;
            assert Par2.repair(input.toFile(),new HashSet<>())==0;
            assert Archives.extract(input.toFile(),output.toFile())==1;
            assert Packed.extract(input.toFile(),output.toFile())==0;
            assert Arrays.equals(expected,Files.readAllBytes(output.resolve("test.bin")));
            System.out.println("SearchDownloadTest passed");
        } finally {
            Files.deleteIfExists(input.resolve("test.zip"));
            Files.deleteIfExists(output.resolve("test.bin"));
            Files.delete(input);
            Files.delete(output);
            Files.delete(root);
        }
    }
}
