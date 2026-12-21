package top.weixiansen574.hybridfilexfer;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.IBinder;
import android.os.SystemClock;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.lang.reflect.Field;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import rikka.shizuku.Shizuku;
import top.weixiansen574.hybridfilexfer.aidl.IIOService;
import top.weixiansen574.hybridfilexfer.aidl.ParcelableRemoteFile;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcDtos;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcPayloads;
import top.weixiansen574.hybridfilexfer.engine.HfxEngineController;
import top.weixiansen574.hybridfilexfer.engine.HfxEngineService;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertTrue;

/** Production stop/unbind to actual resources gone; never uses UiAutomation or kills the app. */
@RunWith(AndroidJUnit4.class)
public class Pr4TeardownTest {
    private final Instrumentation ins = InstrumentationRegistry.getInstrumentation();
    private final Context ctx = ins.getTargetContext();

    private static Object field(Object owner, String name) throws Exception {
        for (Class<?> type = owner instanceof Class<?> ? (Class<?>) owner : owner.getClass(); type != null; type = type.getSuperclass()) {
            try { Field f=type.getDeclaredField(name); f.setAccessible(true); return f.get(owner instanceof Class<?> ? null : owner); }
            catch (NoSuchFieldException absent) { }
        }
        throw new NoSuchFieldException(name);
    }

    private static void note(String text) {
        Bundle status=new Bundle(); status.putString("stream", text+"\n");
        InstrumentationRegistry.getInstrumentation().sendStatus(0,status);
    }

    private static boolean relevant(Thread thread) {
        String name=thread.getName();
        return name.startsWith("hfx-") || name.equals("FileRead") || name.equals("FileWrite")
                || name.equals("SpeedMonitor") || name.startsWith("UL_") || name.startsWith("DL_");
    }

    private static void collect(Set<Thread> owned) {
        for (Thread thread:Thread.getAllStackTraces().keySet()) if (relevant(thread)) owned.add(thread);
    }

    private static long delta(long end,long start){return end<0?-1:end-start;}

    private static Thread blockedBridgeThread(String name, String method) {
        long deadline=SystemClock.elapsedRealtime()+2000;
        do {
            for(java.util.Map.Entry<Thread,StackTraceElement[]> entry:Thread.getAllStackTraces().entrySet()) {
                if(!entry.getKey().getName().equals(name))continue;
                boolean localFrame=false,nativeFrame=false;
                for(StackTraceElement frame:entry.getValue())
                    if(frame.getClassName().startsWith("android.net.Local") && frame.getMethodName().equals(method))localFrame=true;
                    else if(frame.isNativeMethod())nativeFrame=true;
                if(localFrame && nativeFrame)return entry.getKey();
            }
            SystemClock.sleep(5);
        }while(SystemClock.elapsedRealtime()<deadline);
        throw new AssertionError(name+" not observed blocked in "+method);
    }

    private static void bridgeSnapshot(android.net.LocalSocket socket, int id) throws Exception {
        socket.setSoTimeout(2000);
        String request="{\"jsonrpc\":\"2.0\",\"id\":"+id+",\"method\":\"engine.get_snapshot\"}\n";
        socket.getOutputStream().write(request.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        java.io.BufferedReader reader=new java.io.BufferedReader(new java.io.InputStreamReader(
                socket.getInputStream(),java.nio.charset.StandardCharsets.UTF_8));
        String line;
        do {line=reader.readLine();assertNotNull("bridge closed before response",line);}
        while(!new org.json.JSONObject(line).has("id"));
        org.json.JSONObject response=new org.json.JSONObject(line);
        assertEquals(id,response.getInt("id"));assertTrue(response.has("result"));
        assertFalse(response.has("error"));
    }

    @Test public void localBridgeStopAndImmediateRestart() throws Exception {
        final CountDownLatch connected=new CountDownLatch(1);final HfxEngineService[] owner=new HfxEngineService[1];
        ServiceConnection binding=new ServiceConnection(){
            @Override public void onServiceConnected(ComponentName name,IBinder binder){
                try{owner[0]=(HfxEngineService)field(binder,"this$0");}
                catch(Exception failure){throw new AssertionError(failure);}connected.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName name){}
        };
        boolean bound=ctx.bindService(new Intent(ctx,HfxEngineService.class),binding,Context.BIND_AUTO_CREATE);
        assertTrue(bound);
        try {
            assertTrue(connected.await(10,TimeUnit.SECONDS));
            ins.runOnMainSync(owner[0]::startLocalSocketBridge);
            Thread firstAccept=blockedBridgeThread("hfx-local-ipc-accept","accept");
            try(android.net.LocalSocket first=new android.net.LocalSocket()) {
                first.connect(new android.net.LocalSocketAddress(HfxEngineService.ABSTRACT_SOCKET_NAME));
                bridgeSnapshot(first,71);
                Thread firstClient=blockedBridgeThread("hfx-local-ipc-client","read");
                long start=SystemClock.elapsedRealtimeNanos();
                long[] mainStopNs=new long[1];
                ins.runOnMainSync(()->{long now=SystemClock.elapsedRealtimeNanos();owner[0].stopLocalSocketBridge();
                    mainStopNs[0]=SystemClock.elapsedRealtimeNanos()-now;owner[0].startLocalSocketBridge();});
                // Join only on the instrumentation thread; main must already have returned.
                firstAccept.join(1000);firstClient.join(1000);
                assertFalse("old accept survived restart",firstAccept.isAlive());
                assertFalse("idle old client survived stop",firstClient.isAlive());
                assertTrue(SystemClock.elapsedRealtimeNanos()-start<TimeUnit.MILLISECONDS.toNanos(3500));
                try(android.net.LocalSocket second=new android.net.LocalSocket()) {
                    second.connect(new android.net.LocalSocketAddress(HfxEngineService.ABSTRACT_SOCKET_NAME));
                    bridgeSnapshot(second,72);
                    Thread nextAccept=blockedBridgeThread("hfx-local-ipc-accept","accept");
                    Thread nextClient=blockedBridgeThread("hfx-local-ipc-client","read");
                    assertTrue(nextAccept!=firstAccept);
                    ins.runOnMainSync(owner[0]::stopLocalSocketBridge);
                    nextAccept.join(1000);nextClient.join(1000);
                    assertFalse(nextAccept.isAlive());assertFalse(nextClient.isAlive());
                    assertTrue(((java.util.Map<?,?>)field(owner[0],"bridgeClients")).isEmpty());
                    assertNull(field(owner[0],"localBridgeServer"));
                    note("PR4_BRIDGE blocked_accept_observed=true idle_client_observed=true main_stop_ns="+mainStopNs[0]
                            +" main_returned=true immediate_restart=true snapshots=2 old_workers_gone=true next_workers_gone=true clients_empty=true");
                }
            }
        }finally {
            if(owner[0]!=null)ins.runOnMainSync(owner[0]::stopLocalSocketBridge);
            ctx.unbindService(binding);ctx.stopService(new Intent(ctx,HfxEngineService.class));
            if(owner[0]!=null)assertTrue(((CountDownLatch)field(field(owner[0],"lifetime"),"finished")).await(3500,TimeUnit.MILLISECONDS));
        }
    }

    private boolean servicePresent() {
        ActivityManager manager=(ActivityManager)ctx.getSystemService(Context.ACTIVITY_SERVICE);
        for (ActivityManager.RunningServiceInfo info:manager.getRunningServices(100))
            if (HfxEngineService.class.getName().equals(info.service.getClassName())) return true;
        return false;
    }

    private static void writeReceive(IIOService io,long handle,long position,byte[] bytes) throws Exception {
        android.os.ParcelFileDescriptor descriptor=io.openReceive(handle);assertNotNull(descriptor);
        try(android.os.ParcelFileDescriptor.AutoCloseOutputStream stream=new android.os.ParcelFileDescriptor.AutoCloseOutputStream(descriptor)) {
            stream.getChannel().position(position);stream.write(bytes);
        }
    }

    private static byte[] readSynthetic(IIOService io,String path) throws Exception {
        try(android.os.ParcelFileDescriptor.AutoCloseInputStream stream=new android.os.ParcelFileDescriptor.AutoCloseInputStream(io.openReadableFile(path))) {
            return stream.readAllBytes();
        }
    }

    private static void checkReceiveOwnership(IIOService io) throws Exception {
        java.util.concurrent.atomic.AtomicInteger legacyWrites=new java.util.concurrent.atomic.AtomicInteger();
        android.os.Binder oldService=new android.os.Binder(){
            @Override protected boolean onTransact(int code,android.os.Parcel input,android.os.Parcel output,int flags) throws android.os.RemoteException {
                if(code==13){output.writeNoException();output.writeString(null);return true;}
                if(code==2 || code==7 || code==15)legacyWrites.incrementAndGet();
                return false; // Real Binder proxy observes an unimplemented new transaction.
            }
        };
        IIOService oldIo=IIOService.Stub.asInterface(oldService);
        java.util.concurrent.LinkedBlockingDeque<java.nio.ByteBuffer> pool=new java.util.concurrent.LinkedBlockingDeque<>();
        top.weixiansen574.hybridfilexfer.droidcore.DroidWriteFileCall legacyWriter=
                new top.weixiansen574.hybridfilexfer.droidcore.DroidWriteFileCall(pool,1,oldIo);
        java.nio.ByteBuffer block=java.nio.ByteBuffer.allocate(1);block.put((byte)1);
        legacyWriter.putBlock(new top.weixiansen574.hybridfilexfer.core.FileBlock(true,0,
                "/sdcard/HFX_PR4_CANCEL_20261221/unsupported",0,1,0,1,block),0);
        legacyWriter.finishChannel(0);
        boolean unsupported=false;
        try{legacyWriter.call();}catch(Exception failure){unsupported=true;}
        assertTrue("old service must fail closed",unsupported);assertEquals(0,legacyWrites.get());
        String root="/sdcard/HFX_PR4_CANCEL_20261221/backend";
        assertFalse(io.fileExists(root));assertNull(io.tryMkdirs(root));
        try {
            String cancelled=root+"/cancelled";
            long first=io.beginReceive(cancelled,8);assertTrue(first>0);
            writeReceive(io,first,0,new byte[]{1,2,3,4});assertTrue(io.abortReceive(first,true));
            assertFalse(io.fileExists(cancelled));
            String completed=root+"/complete";
            long normal=io.beginReceive(completed,4);writeReceive(io,normal,0,new byte[]{9,8,7,6});
            assertTrue("actual destination filesystem must support atomic no-replace",io.completeReceive(normal,1730000000000L));
            assertArrayEquals(new byte[]{9,8,7,6},readSynthetic(io,completed));
            long overwrite=io.beginReceive(completed,4);writeReceive(io,overwrite,0,new byte[]{1,2,3,4});
            assertTrue(io.completeReceive(overwrite,1730000000000L));
            assertArrayEquals(new byte[]{1,2,3,4},readSynthetic(io,completed));
            long partial=io.beginReceive(completed,8);writeReceive(io,partial,4,new byte[]{5,6,7,8});
            assertTrue(io.abortReceive(partial,true));
            assertArrayEquals(new byte[]{1,2,3,4,5,6,7,8},readSynthetic(io,completed));
            String conflict=root+"/conflict";
            long pending=io.beginReceive(conflict,4);writeReceive(io,pending,0,new byte[]{1,2,3,4});
            try(android.os.ParcelFileDescriptor.AutoCloseOutputStream stream=new android.os.ParcelFileDescriptor.AutoCloseOutputStream(io.createAndOpenWriteableFile(conflict,2))) {stream.write(new byte[]{7,7});}
            assertFalse(io.completeReceive(pending,1730000000000L));assertFalse(io.abortReceive(pending,true));
            assertArrayEquals(new byte[]{7,7},readSynthetic(io,conflict));
            long rebound=io.beginReceive(root+"/rebound",4);assertTrue(rebound>0);
            String stage=null;
            for(int slice:io.listFiles(root))for(ParcelableRemoteFile child:io.getAndRemoveFileListSlice(slice))
                if(child.isDirectory() && child.getName().startsWith(".hfx-receive-"))stage=child.getPath()+"/data";
            assertNotNull(stage);
            // Evict/close the sole client channel; only production may pin the identity.
            writeReceive(io,rebound,0,new byte[]{1,2,3,4});
            assertTrue(io.deleteFile(stage));
            try(android.os.ParcelFileDescriptor.AutoCloseOutputStream stream=new android.os.ParcelFileDescriptor.AutoCloseOutputStream(io.createAndOpenWriteableFile(stage,2))) {stream.write(new byte[]{6,6});}
            assertNull(io.openReceive(rebound));
            assertFalse(io.abortReceive(rebound,true));assertFalse(io.completeReceive(rebound,0));
            assertArrayEquals(new byte[]{6,6},readSynthetic(io,stage));assertFalse(io.fileExists(root+"/rebound"));
            note("PR4_RECEIVE root_binder=true actual_shared_storage=true cancel_absent=true normal_bytes=true overwrite_bytes=true partial_prefix_preserved=true publication_conflict_preserved=true staging_rebind_preserved=true");
        } finally {assertTrue(io.deleteFile(root));}
    }

    private static void assertPinsClosed(OwnedReceiveFile file,android.os.ParcelFileDescriptor pin,
                                         android.os.ParcelFileDescriptor directory) throws Exception {
        assertNull(field(file,"identityPin"));assertNull(field(file,"directoryPin"));
        assertFalse(pin.getFileDescriptor().valid());
        if(directory!=null)assertFalse(directory.getFileDescriptor().valid());
    }

    @Test public void receiveIdentityPinsAndCompletionInterleaving() throws Exception {
        java.io.File root=java.nio.file.Files.createTempDirectory(ctx.getCacheDir().toPath(),"pr4-pins-").toFile();
        IOServiceImpl io=new IOServiceImpl();
        try {
            java.io.File target=new java.io.File(root,"existing"),moved=new java.io.File(root,"moved");
            java.nio.file.Files.write(target.toPath(),new byte[]{1,2,3,4});
            OwnedReceiveFile receive=new OwnedReceiveFile(target.getPath(),4);
            android.os.ParcelFileDescriptor pin=(android.os.ParcelFileDescriptor)field(receive,"identityPin");
            long replacementTime=1720000000000L;
            boolean refused=false;
            try {receive.complete(1730000000000L,()->{
                assertTrue(target.renameTo(moved));
                try {java.nio.file.Files.write(target.toPath(),new byte[]{9,9});}
                catch(java.io.IOException failure){throw new AssertionError(failure);}
                assertTrue(target.setLastModified(replacementTime));
            });}catch(java.io.IOException expected){refused=true;}
            assertTrue("rebind between validation and metadata must fail completion",refused);
            assertArrayEquals(new byte[]{9,9},java.nio.file.Files.readAllBytes(target.toPath()));
            assertEquals(replacementTime,target.lastModified());assertEquals(1730000000000L,moved.lastModified());
            assertPinsClosed(receive,pin,null);

            // No test descriptor is opened: unlink/recreate cannot recycle the pinned inode.
            java.io.File cancelled=new java.io.File(root,"rebound");
            receive=new OwnedReceiveFile(cancelled.getPath(),4);
            pin=(android.os.ParcelFileDescriptor)field(receive,"identityPin");
            android.os.ParcelFileDescriptor directory=(android.os.ParcelFileDescriptor)field(receive,"directoryPin");
            java.io.File data=(java.io.File)field(receive,"data");
            long originalInode=android.system.Os.fstat(pin.getFileDescriptor()).st_ino;
            for(int i=0;i<32;i++) {
                assertTrue(data.delete());java.nio.file.Files.write(data.toPath(),new byte[]{6,6});
                assertTrue(originalInode!=android.system.Os.lstat(data.getPath()).st_ino);
            }
            refused=false;try{receive.abort(true);}catch(java.io.IOException expected){refused=true;}
            assertTrue(refused);assertArrayEquals(new byte[]{6,6},java.nio.file.Files.readAllBytes(data.toPath()));
            assertPinsClosed(receive,pin,directory);

            java.util.Map<?,?> leases=(java.util.Map<?,?>)field(io,"receives");
            for(int i=0;i<IOServiceImpl.MAX_ACTIVE_RECEIVES;i++)
                assertTrue(io.beginReceive(new java.io.File(root,"lease-"+i).getPath(),0)>0);
            assertEquals(IOServiceImpl.MAX_ACTIVE_RECEIVES,leases.size());
            java.io.File overflow=new java.io.File(root,"overflow");
            assertEquals(0,io.beginReceive(overflow.getPath(),0));assertFalse(overflow.exists());
            java.util.List<android.os.ParcelFileDescriptor> pins=new java.util.ArrayList<>();
            for(Object lease:leases.values()) {
                pins.add((android.os.ParcelFileDescriptor)field(lease,"identityPin"));
                pins.add((android.os.ParcelFileDescriptor)field(lease,"directoryPin"));
            }
            assertTrue(io.completeReceive(1,1730000000000L));assertTrue(io.abortReceive(2,true));
            assertFalse(io.completeReceive(3,-1)); // failed metadata must also release its lease
            assertEquals(IOServiceImpl.MAX_ACTIVE_RECEIVES-3,leases.size());
            io.closeReceives();assertTrue(leases.isEmpty());
            for(android.os.ParcelFileDescriptor held:pins)assertFalse(held.getFileDescriptor().valid());
            assertTrue(io.beginReceive(new java.io.File(root,"capacity-reused").getPath(),0)>0);
            io.closeReceives();
            note("PR4_PINS completion_rebind_refused=true replacement_metadata_preserved=true production_pin_only=true inode_recreates=32 capacity=128 pins_max=256 terminal_and_service_release=true capacity_reused=true");
        }finally {io.closeReceives();assertTrue(io.deleteFile(root.getPath()));}
    }

    @Test public void productionStopThroughThreadsBinderAndService() throws Exception {
        assertTrue(Shizuku.pingBinder()); assertEquals(0,Shizuku.checkSelfPermission());
        final CountDownLatch connected=new CountDownLatch(1);
        final Object[] service=new Object[1];
        final ServiceConnection binding=new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                try { service[0]=field(binder,"this$0"); } catch (Exception e) { throw new AssertionError(e); }
                connected.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName name) { }
        };
        Activity activity=null; boolean bound=false;
        try {
            activity=ins.startActivitySync(new Intent(ctx,MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            bound=ctx.bindService(new Intent(ctx,HfxEngineService.class),binding,Context.BIND_AUTO_CREATE);
            assertTrue(bound); assertTrue(connected.await(10,TimeUnit.SECONDS)); assertNotNull(service[0]);
            HfxEngineController controller=(HfxEngineController)field(service[0],"controller");
            IpcPayloads.ServerStartParams params=new IpcPayloads.ServerStartParams();
            params.ioMode=2; params.port=5740; params.localBufferCount=16; params.remoteBufferCount=16;
            IpcDtos.RailSelection rail=new IpcDtos.RailSelection();
            rail.name="USB_ADB"; rail.ip="127.0.0.1"; rail.railType="ADB"; params.selectedRails.add(rail);
            assertTrue(controller.startServer(params).ok);
            assertTrue(((CountDownLatch)field(controller,"activeServerBoundLatch")).await(10,TimeUnit.SECONDS));
            Object server=field(controller,"activeServer");
            assertNotNull(server);
            assertTrue(((top.weixiansen574.hybridfilexfer.core.AbstractHFXServer)server).getBoundPort()>0);
            if ("true".equals(InstrumentationRegistry.getArguments().getString("pc_phase"))) {
                note("PR4_PC_READY");
                long until=SystemClock.elapsedRealtime()+30000;
                while(!"CONNECTED".equals(String.valueOf(field(controller,"state"))) && SystemClock.elapsedRealtime()<until)SystemClock.sleep(10);
                assertEquals("CONNECTED",String.valueOf(field(controller,"state")));
                note("PR4_PC_CONNECTED");
                until=SystemClock.elapsedRealtime()+15000;
                while((!"IDLE".equals(String.valueOf(field(controller,"state"))) || field(controller,"activeServer")!=null
                        || field(service[0],"activeIoConnection")!=null) && SystemClock.elapsedRealtime()<until)SystemClock.sleep(10);
                assertEquals("IDLE",String.valueOf(field(controller,"state")));
                note("PR4_PC_SESSION_RELEASED");
                return; // The Android stop test runs independently on a fresh production lifetime.
            }
            IIOService io=(IIOService)field(server,"ioService"); assertTrue(io.fileExists("/system/bin/sh"));
            note("PR4_ROOT_IO_READY");
            checkReceiveOwnership(io);
            IBinder ioBinder=io.asBinder(); assertTrue(ioBinder.isBinderAlive());
            String extra=(String)field(HfxEngineService.class,"EXTRA_ENABLE_LOCAL_SOCKET_BRIDGE");
            ctx.startService(new Intent(ctx,HfxEngineService.class).putExtra(extra,true));
            ins.waitForIdleSync();
            Thread blockedAccept=blockedBridgeThread("hfx-local-ipc-accept","accept");
            note("PR4_ACCEPT_PRECONDITION blocked_in_local_accept=true alive="+blockedAccept.isAlive());
            Set<Thread> owned=new HashSet<>(); collect(owned);
            assertTrue(owned.stream().anyMatch(t->t.getName().equals("hfx-android-server") && t.isAlive()));
            assertTrue(owned.stream().anyMatch(t->t.getName().equals("hfx-local-ipc-accept") && t.isAlive()));
            ExecutorService[] executors={(ExecutorService)field(controller,"serverExecutor"),
                    (ExecutorService)field(controller,"transferExecutor"),(ExecutorService)field(controller,"pairExecutor")};
            Object lifetime=field(service[0],"lifetime");
            CountDownLatch cleanup=(CountDownLatch)field(lifetime,"finished");
            String action=(String)field(HfxEngineService.class,"ACTION_STOP_ENGINE");
            long start=SystemClock.elapsedRealtimeNanos();
            ctx.startService(new Intent(ctx,HfxEngineService.class).setAction(action));
            Activity closing=activity; ins.runOnMainSync(closing::finish); activity=null;
            ctx.unbindService(binding); bound=false;
            long stoppedAt=-1, binderAt=-1, workersAt=-1, serviceAt=-1, cleanupAt=-1;
            long acceptAt=-1,executorsAt=-1;
            int living=1; boolean present=true, terminated=false;
            long elapsed;
            do {
                collect(owned);
                long now=SystemClock.elapsedRealtimeNanos();
                if ((boolean)field(lifetime,"stopping") && stoppedAt<0) stoppedAt=now;
                if (!ioBinder.isBinderAlive() && binderAt<0) binderAt=now;
                if (cleanup.getCount()==0 && cleanupAt<0) cleanupAt=now;
                living=0; for (Thread thread:owned) if(thread.isAlive()) living++;
                terminated=true; for (ExecutorService executor:executors) terminated &= executor.isTerminated();
                if(!blockedAccept.isAlive() && acceptAt<0)acceptAt=now;
                if(terminated && executorsAt<0)executorsAt=now;
                if(living==0 && terminated && workersAt<0) workersAt=now;
                present=servicePresent(); if(!present && serviceAt<0)serviceAt=SystemClock.elapsedRealtimeNanos();
                elapsed=SystemClock.elapsedRealtimeNanos()-start;
                if(binderAt>=0 && cleanupAt>=0 && living==0 && terminated && !present)break;
                SystemClock.sleep(10);
            } while(elapsed<TimeUnit.MILLISECONDS.toNanos(3500));
            elapsed=SystemClock.elapsedRealtimeNanos()-start;
            note("PR4_TEARDOWN elapsed_ns="+elapsed+" stopped_ns="+delta(stoppedAt,start)
                    +" binder_dead_ns="+delta(binderAt,start)+" cleanup_done_ns="+delta(cleanupAt,start)
                    +" workers_gone_ns="+delta(workersAt,start)+" service_gone_ns="+delta(serviceAt,start)
                    +" accept_gone_ns="+delta(acceptAt,start)+" executors_gone_ns="+delta(executorsAt,start)
                    +" owned_threads="+owned.size()+" living="+living+" executors_terminated="+terminated
                    +" service_present="+present+" io_alive="+ioBinder.isBinderAlive()+" app_process_allowed=true");
            for(Thread thread:owned)if(thread.isAlive()) {
                StringBuilder stack=new StringBuilder();
                for(StackTraceElement frame:thread.getStackTrace()) {
                    if(stack.length()>500)break;
                    stack.append(frame.getClassName()).append('.').append(frame.getMethodName()).append(';');
                }
                note("PR4_LIVING thread="+thread.getName()+" state="+thread.getState()+" daemon="+thread.isDaemon()+" stack="+stack);
            }
            assertFalse("IO Binder still alive",ioBinder.isBinderAlive());
            assertTrue("blocked accept exit not observed",acceptAt>=0);
            assertEquals("cleanup not completed",0,cleanup.getCount());
            assertEquals("owned workers alive",0,living); assertTrue("executors not terminated",terminated);
            assertFalse("framework service still present",present);
            assertTrue("production stop/unbind exceeded 3500ms",elapsed<=TimeUnit.MILLISECONDS.toNanos(3500));
        } finally {
            if(activity!=null){Activity a=activity;ins.runOnMainSync(a::finish);}
            if(bound)ctx.unbindService(binding);
            ctx.stopService(new Intent(ctx,HfxEngineService.class));
        }
    }
}
