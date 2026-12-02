package com.bydcollector.collector.maintenance;

import android.database.sqlite.SQLiteDatabase;
import com.bydcollector.collector.util.DurableFiles;
import java.io.*;
import java.nio.file.Files;
import java.util.*;
import java.util.zip.*;
import kotlin.Unit;

/** Real SQLite bytes and ZIP/filesystem operations, without a substituted verifier. */
public final class ArchiveRecoveryDeviceCheck {
    static void require(boolean ok,String detail) { if(!ok) throw new AssertionError(detail); }
    static void entry(ZipOutputStream zip,String name,byte[] data) throws Exception {
        CRC32 crc=new CRC32(); crc.update(data); ZipEntry e=new ZipEntry(name);
        e.setMethod(ZipEntry.STORED); e.setSize(data.length); e.setCompressedSize(data.length); e.setCrc(crc.getValue());
        zip.putNextEntry(e); zip.write(data); zip.closeEntry();
    }
    public static void main(String[] args) throws Exception {
        File root=new File(args[0]); DurableFiles.ensureDirectory(root);
        File db=new File(root.getParentFile(),"bydcollector_telemetry.db");
        try(SQLiteDatabase sqlite=SQLiteDatabase.openOrCreateDatabase(db,null)) {
            sqlite.execSQL("CREATE TABLE IF NOT EXISTS evidence (value TEXT)");
            sqlite.execSQL("INSERT INTO evidence VALUES ('retained archive bytes')");
        }
        byte[] database=Files.readAllBytes(db.toPath());
        var ctor=Arrays.stream(ArchiveStorageManager.class.getConstructors()).filter(c->c.getParameterCount()==12).findFirst().get();
        ArchiveStorageManager manager=(ArchiveStorageManager)ctor.newInstance(root,db,new File(root.getParentFile(),"secondary.db"),
            null,null,null,null,null,null,null,1016,null);
        for(String scenario:Arrays.asList("partial-cleanup","mismatched-raw","unexpected-entry","bad-crc")) {
            File raw=new File(root,"bydcollector_telemetry_"+scenario); DurableFiles.ensureDirectory(raw);
            byte[] marker="state=PASSED\n".getBytes("UTF-8");
            File markerFile=new File(raw,".archive-verification"); Files.write(markerFile.toPath(),marker);
            File rawDb=new File(raw,db.getName()); Files.write(rawDb.toPath(),database);
            File target=new File(root,raw.getName()+".zip");
            try(ZipOutputStream zip=new ZipOutputStream(new FileOutputStream(target))) {
                entry(zip,db.getName(),database); entry(zip,".archive-verification",marker);
                if(scenario.equals("unexpected-entry")) entry(zip,"unexpected",new byte[]{1});
            }
            if(scenario.equals("partial-cleanup")) Files.delete(rawDb.toPath());
            if(scenario.equals("mismatched-raw")) try(FileOutputStream out=new FileOutputStream(rawDb,true)){out.write(1);}
            if(scenario.equals("bad-crc")) try(RandomAccessFile out=new RandomAccessFile(target,"rw")) {
                long offset=30+db.getName().getBytes("UTF-8").length+100;
                out.seek(offset); int value=out.read(); out.seek(offset); out.write(value^1);
            }
            List<ArchiveStorageJobStatus> statuses=new ArrayList<>();
            boolean result=manager.compressRawArchiveDirectory(raw,s->{statuses.add(s);return Unit.INSTANCE;});
            if(scenario.equals("partial-cleanup")) {
                require(result && !raw.exists() && target.isFile(),"partial cleanup did not finish");
                try(ZipFile zip=new ZipFile(target)) {
                    ByteArrayOutputStream bytes=new ByteArrayOutputStream();
                    try(InputStream in=zip.getInputStream(zip.getEntry(db.getName()))) { byte[] b=new byte[8192];int n;while((n=in.read(b))!=-1)bytes.write(b,0,n); }
                    require(Arrays.equals(database,bytes.toByteArray()),"archive bytes changed");
                }
            } else {
                require(!result && rawDb.exists() && target.exists(),"uncertain evidence removed: "+scenario);
                require(statuses.get(statuses.size()-1).getErrorDetail()!=null,"original failure missing: "+scenario);
            }
        }
        File corruptRaw=new File(root,"bydcollector_telemetry_invalid-sqlite"); DurableFiles.ensureDirectory(corruptRaw);
        Files.write(new File(corruptRaw,db.getName()).toPath(),new byte[8192]);
        List<ArchiveStorageJobStatus> failures=new ArrayList<>();
        require(!manager.compressRawArchiveDirectory(corruptRaw,s->{failures.add(s);return Unit.INSTANCE;}),"corrupt SQLite accepted");
        String detail=failures.get(failures.size()-1).getErrorDetail();
        require(detail!=null && detail.contains("SQLite") && new File(corruptRaw,db.getName()).isFile(),"original SQLite error or bytes lost");
        System.out.println("PASS Android partial raw cleanup with retained SQLite bytes; mismatches, extra ZIP entries, CRC corruption and SQLite errors preserve evidence with diagnostics");
    }
}
