package com.bydcollector.collector.util;

import com.bydcollector.collector.util.DurableFiles;
import com.bydcollector.collector.direct.HelperTelegramLane;
import com.bydcollector.collector.telegram.*;
import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

public class DurableFilesDeviceCheck {
  static void require(boolean ok, String reason) { if (!ok) throw new AssertionError(reason); }
  static String text(File f) throws Exception { return new String(Files.readAllBytes(f.toPath()), "UTF-8"); }
  public static void main(String[] args) throws Exception {
    File root = new File(args[0]); DurableFiles.ensureDirectory(root);
    File target = new File(root,"nested/value");
    DurableFiles.write(target,"first".getBytes("UTF-8"));
    DurableFiles.write(target,"second".getBytes("UTF-8"));
    require(text(target).equals("second"),"replace/reopen");
    DurableFiles.move(target,new File(target+".bak"));
    Files.write(target.toPath(),"unfinished-base".getBytes("UTF-8"));
    Files.write(new File(target+".new").toPath(),"unfinished-new".getBytes("UTF-8"));
    try (var recovered = DurableFiles.openRead(target)) { require(recovered.read() == 's', "legacy recovery readable"); }
    require(text(target).equals("second"),"legacy backup recovery");
    Set<String> retained = new HashSet<>();
    for(File f:target.getParentFile().listFiles()) if(f.getName().contains(".interrupted-")) retained.add(text(f));
    require(retained.equals(new HashSet<>(Arrays.asList("unfinished-base","unfinished-new"))),"interrupted inputs retained");
    File blocked = new File(root,"blocked"); DurableFiles.ensureDirectory(blocked);
    Files.write(new File(blocked,"evidence").toPath(),"original".getBytes("UTF-8"));
    try { DurableFiles.write(blocked,"pending".getBytes("UTF-8")); throw new AssertionError("rename must fail"); }
    catch(IOException expected) { require(expected.getCause()!=null,"original OS error"); }
    require(text(new File(blocked,"evidence")).equals("original"),"original survives");
    File pending = Arrays.stream(root.listFiles()).filter(f -> f.getName().endsWith(".pending")).findFirst().get();
    require(text(pending).equals("pending"),"pending survives failure");
    StringBuilder hash = new StringBuilder();
    for(byte b:MessageDigest.getInstance("SHA-256").digest("device-check".getBytes("UTF-8"))) hash.append(String.format("%02x",b&255));
    var key = new TelegramHelperAttemptKey(UUID.randomUUID(),UUID.randomUUID(),1,hash.toString(),hash.toString(),hash.toString());
    File ledger=new File(root,"ledger"); var lane=new HelperTelegramLane(ledger);
    require(lane.telegramRecover(key).getState()==TelegramHelperState.AMBIGUOUS,"recover absent exact attempt");
    lane.closeAfterDrain();
    lane=new HelperTelegramLane(ledger);
    require(lane.telegramQuery(key).getState()==TelegramHelperState.AMBIGUOUS,"ledger reopens");
    File journal = new File(ledger, key.getOwnerId() + ".json");
    Files.write(journal.toPath(), "{broken-ledger".getBytes("UTF-8"));
    require(lane.telegramQuery(key).getAmbiguity() == TelegramHelperAmbiguity.LEDGER_CORRUPT, "detect corrupt ledger");
    require(lane.telegramRecover(key).getAmbiguity() == TelegramHelperAmbiguity.LEDGER_RECOVERED, "recover corrupt ledger");
    lane.closeAfterDrain();
    lane = new HelperTelegramLane(ledger);
    require(lane.telegramQuery(key).getAmbiguity() == TelegramHelperAmbiguity.LEDGER_RECOVERED, "recovered ledger reopens");
    File evidence = new File(ledger, "recovery-" + key.getAttemptId());
    File[] originals = evidence.listFiles((dir, name) -> name.startsWith(journal.getName() + "."));
    require(originals != null && originals.length == 1 && text(originals[0]).equals("{broken-ledger"),
        "cross-directory move retains the original ledger");
    require(lane.telegramReconcile(key).getOwnerRetired(),"retirement persisted");
    lane.closeAfterDrain(); lane=new HelperTelegramLane(ledger);
    require(lane.telegramReconcile(key).getOwnerRetired(),"retirement reopens");
    lane.closeAfterDrain();
    // The real client rejects this configuration before opening HTTP; no dependency is substituted.
    var request = new TelegramSendMessage("invalid-token", "not-a-destination", "configuration check");
    var protocol = TelegramHelperProtocol.INSTANCE;
    var sendKey = new TelegramHelperAttemptKey(UUID.randomUUID(),UUID.randomUUID(),1,
        protocol.requestDigest(request),protocol.destinationDigest(request),protocol.dedupeReference("device-check"));
    File sendLedger = new File(root,"send-ledger"); lane = new HelperTelegramLane(sendLedger);
    require(lane.telegramSubmit(sendKey,request).getState()==TelegramHelperState.RUNNING,"STARTED commit");
    long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
    TelegramHelperOutcome result;
    while ((result=lane.telegramQuery(sendKey)).getState()==TelegramHelperState.RUNNING && System.nanoTime()<deadline) Thread.sleep(10);
    require(result.getState()==TelegramHelperState.RESULT && result.getResult() instanceof TelegramSendResult.Failure,"real client result");
    lane.closeAfterDrain(); lane=new HelperTelegramLane(sendLedger);
    require(lane.telegramQuery(sendKey).getState()==TelegramHelperState.RESULT,"RESULT survives reopen");
    require(lane.telegramAck(sendKey).getState()==TelegramHelperState.ACKED,"ACK persisted");
    lane.closeAfterDrain(); lane=new HelperTelegramLane(sendLedger);
    require(lane.telegramQuery(sendKey).getState()==TelegramHelperState.ACKED,"ACK survives reopen");
    lane.closeAfterDrain();
    System.out.println("PASS actual Android sync/rename/reopen/legacy/real I/O failure; Telegram STARTED/RESULT/ACK/recovery/retirement; no HTTP sent");
  }
}
