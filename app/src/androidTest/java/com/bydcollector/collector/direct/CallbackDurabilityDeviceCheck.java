package com.bydcollector.collector.direct;

import android.os.Parcel;
import com.bydcollector.collector.util.DurableFiles;
import java.io.File;
import java.nio.file.Files;
import java.util.*;
import org.json.JSONObject;

/** Real spool and Binder Parcel paths; no fake transport or storage responses. */
public final class CallbackDurabilityDeviceCheck {
    static void require(boolean ok, String detail) { if (!ok) throw new AssertionError(detail); }
    static TelemetryCallbackBatch batch(int stream, long sequence) {
        return new TelemetryCallbackBatch("check-boot", "check-generation", stream, 1, sequence,
            Collections.singletonList(new TelemetryCallbackBatch.Event(sequence, 1009, 1145045000,
                TelemetryCallbackBatch.TYPE_INT, 558, null, System.currentTimeMillis(), 100, null, "ok")));
    }
    static CallbackSpool.Descriptor page(CallbackSpoolBinder binder, int stream) {
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            CallbackSpoolBinder.writeDescriptor(data, null); data.writeLong(0);
            data.writeInt(4096); data.setDataPosition(0);
            binder.onTransact(CollectorHelperProtocol.TX_CALLBACK_PENDING_PAGE, stream, data, reply);
            reply.setDataPosition(0); require(reply.readInt()==CollectorHelperProtocol.STATUS_OK,"page status");
            reply.readString(); return CallbackSpoolBinder.readDescriptor(reply);
        } finally { data.recycle(); reply.recycle(); }
    }
    static int reject(CallbackSpoolBinder binder, CallbackSpool.Descriptor descriptor) {
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            CallbackSpoolBinder.writeDescriptor(data, descriptor);
            data.writeString("import rejected: unsupported schema"); data.setDataPosition(0);
            binder.onTransact(CollectorHelperProtocol.TX_CALLBACK_QUARANTINE, descriptor.stream, data, reply);
            reply.setDataPosition(0);
            int status=reply.readInt(); int affected=reply.readInt(); String error=reply.readString();
            System.out.println("quarantine status="+status+" affected="+affected+" error="+error);
            return status;
        } finally { data.recycle(); reply.recycle(); }
    }
    public static void main(String[] args) throws Exception {
        File root=new File(args[0]); DurableFiles.ensureDirectory(root);
        File disk=new File(root,"disk");
        CallbackSpool.Descriptor descriptor;
        TelemetryCallbackBatch batch=batch(1,1);
        try(CallbackSpool spool=CallbackSpool.openForTest(disk,65536)) {
            require(spool.appendRetained(batch)==CallbackSpool.AppendResult.SUCCESS,"append");
            require(spool.appendRetained(batch)==CallbackSpool.AppendResult.DUPLICATE,"duplicate");
            descriptor=spool.oldest();
            require(spool.quarantine(descriptor,"unsupported schema")==1,"quarantine");
        }
        try(CallbackSpool spool=CallbackSpool.openForTest(disk,65536)) {
            require(spool.quarantine(descriptor,"unsupported schema")==1,"idempotent reopen");
            File raw=new File(disk,descriptor.fileName+".cbbad");
            require(Arrays.equals(batch.encode(),Files.readAllBytes(raw.toPath())),"raw bytes retained");
            File meta=Arrays.stream(disk.listFiles()).filter(f->f.getName().startsWith("quarantine_")).findFirst().get();
            JSONObject json=new JSONObject(new String(Files.readAllBytes(meta.toPath()),"UTF-8"));
            require(json.getString("reason").equals("unsupported schema") && json.getBoolean("complete"),"reason retained");
            require(spool.status().footprintBytes==Arrays.stream(disk.listFiles()).filter(File::isFile).mapToLong(File::length).sum(),"quota accounting");
        }
        File liveRoot=new File(root,"live");
        DurableFiles.ensureDirectory(liveRoot);
        File fill=new File(liveRoot,"quota-evidence"); Files.write(fill.toPath(),new byte[16384]);
        try(CallbackSpool main=CallbackSpool.openForTest(liveRoot,16384);
            CallbackSpool second=CallbackSpool.openForTest(new File(root,"secondary"),16384);
            CallbackSpoolBinder binder=new CallbackSpoolBinder(main,second)) {
            require(binder.deliver(batch(1,2),true)==CallbackSpool.AppendResult.SUCCESS,"live accept");
            CallbackSpool.Descriptor live=page(binder,1); require(live!=null,"live page");
            require(reject(binder,live)==CollectorHelperProtocol.STATUS_SPOOL_UNAVAILABLE,"capacity must reject");
            require(live.equals(page(binder,1)),"live batch must remain");
            // Android's filesystem timestamp may have whole-second precision for external changes.
            Thread.sleep(1_100);
            Files.delete(fill.toPath());
            require(reject(binder,live)==CollectorHelperProtocol.STATUS_OK,"retry persisted");
            require(Arrays.stream(liveRoot.listFiles()).anyMatch(f->f.getName().endsWith(".cbbad")),"memory raw persisted");
        }
        System.out.println("PASS actual Android spool sync, reopen, raw/reason quarantine, quota accounting and Binder retention on capacity failure");
    }
}
