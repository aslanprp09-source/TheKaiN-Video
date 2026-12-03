package com.thekain.runtime.lab;

import android.app.ActivityManager;
import android.content.*;
import android.os.*;
import org.json.JSONObject;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Capability broker with libc-only lease JNI. Never loads libpython or executes Python. */
public final class IsolatedRuntime implements AutoCloseable {
    private static final AtomicBoolean LEASE=new AtomicBoolean();
    private static volatile IsolatedRuntime.Operation LIVE;
    private static final long SAMPLE=40,CLEANUP=2500;
    private final Context context;
    private final File fixtureHome;
    private final IsolatedTransport.Factory sourceTransport;
    private final IsolatedLease lease;
    private final Executor notificationExecutor;
    private final HandlerThread thread=new HandlerThread("isolated-supervisor");
    private final Handler supervisor;
    private volatile long supervisorTick=SystemClock.elapsedRealtime();
    private final ThreadPoolExecutor diagnosticQueries=new ThreadPoolExecutor(1,1,0,TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(1),task->{Thread t=new Thread(task,"isolated-diagnostic-query");t.setDaemon(true);return t;});
    private final ExecutorService preparation=Executors.newSingleThreadExecutor();
    private volatile Operation active;
    // Trusted local test seam only: never configured by IPC or source analysis.
    volatile java.util.function.Consumer<Operation> protocolRefusalProbe;
    synchronized long liveFrameProbeSequence(Operation o) {
        if(!current(o) || o.retiring || o.mode!=IsolatedInput.CHILD_FRAME || o.request.operation!=RuntimeRequest.PROBE
                || !o.pythonEntered || o.kernel==null || o.kernel.dead)throw new IllegalStateException("FRAME_CHILD_NOT_LIVE");
        return o.sequence;
    }
    private boolean closed;
    public IsolatedRuntime(Context context) {
        this(context,null);
    }
    IsolatedRuntime(Context context,File fixtureHome) {
        this(context,fixtureHome,null);
    }
    // Test seam for delayed notifications, never an IPC-controlled executor.
    IsolatedRuntime(Context context,File fixtureHome,Executor notificationExecutor) {
        this(context,fixtureHome,notificationExecutor,null);
    }
    public static IsolatedRuntime forSourceAnalysis(Context context,IsolatedTransport.Factory transport) {
        if(transport==null)throw new IllegalArgumentException("SOURCE_TRANSPORT_REQUIRED");
        return new IsolatedRuntime(context,null,null,transport);
    }
    private IsolatedRuntime(Context context,File fixtureHome,Executor notificationExecutor,IsolatedTransport.Factory sourceTransport) {
        try {
            if(!ProcessIdentity.read("/proc/self/cmdline",512).split("\u0000",2)[0].equals(context.getPackageName()))
                throw new IllegalStateException("OWNER_REQUIRED");
        }catch(IOException e) {throw new IllegalStateException("OWNER_IDENTITY_UNAVAILABLE",e);}
        this.context=context.getApplicationContext();this.fixtureHome=fixtureHome;this.sourceTransport=sourceTransport;this.notificationExecutor=notificationExecutor;lease=new IsolatedLease(this.context);
        thread.start();supervisor=new Handler(thread.getLooper());
    }
    enum SourceStage {SUBMITTED,PREPARATION_STARTED,GUARD_READY,RESOURCE_INVENTORY_READ,RESOURCE_ZIP_ENTRIES_WRITTEN,
        RESOURCE_ZIP_FINALIZED,RESOURCE_ZIP_DIGEST_READY,PREPARATION_INTERRUPTED,RESOURCES_READY,NETWORK_CLIENT_CREATED,BIND_REQUESTED,SERVICE_CONNECTED,
        SUPERVISOR_AUTHENTICATED,CHILD_ANNOUNCED,LIMITS_ARMED,PYTHON_ENTERED,FIRST_FETCH_ENTERED,FIRST_FETCH_RETURNED,RETIRING,COMPLETED}
    /** First observation per fixed stage, bounded to the enum. Diagnostics never grant death/admission. */
    private static final class SourceTimeline {
        private final EnumMap<SourceStage,long[]> events=new EnumMap<>(SourceStage.class);
        synchronized void mark(SourceStage stage,long preparationCpuMs) {
            if(!events.containsKey(stage))events.put(stage,new long[]{SystemClock.elapsedRealtime(),System.currentTimeMillis(),preparationCpuMs});
        }
        synchronized JSONObject snapshot() throws org.json.JSONException {
            org.json.JSONArray rows=new org.json.JSONArray();
            for(Map.Entry<SourceStage,long[]> e:events.entrySet()) {
                long[] values=e.getValue();
                JSONObject row=new JSONObject().put("phase",e.getKey().name()).put("elapsed_ms",values[0]).put("wall_ms",values[1]);
                if(values[2]>=0)row.put("preparation_cpu_ms",values[2]);
                rows.put(row);
            }
            return new JSONObject().put("limit",SourceStage.values().length).put("events",rows).put("diagnostic_only",true).put("grants_death_proof",false);
        }
    }
    public final class Operation {
        public final String id;
        final RuntimeRequest request;final int mode;
        final long submitted;
        final CompletableFuture<Outcome> future=new CompletableFuture<>();
        final OperationTrace trace=new OperationTrace();
        final SourceTimeline sourceTimeline=new SourceTimeline();
        void sourcePhase(SourceStage stage) {if(request.operation==RuntimeRequest.SOURCE_ANALYZE)sourceTimeline.mark(stage,-1);}
        private void preparationPhase(SourceStage stage,long cpuStart) {
            if(request.operation!=RuntimeRequest.SOURCE_ANALYZE)return;
            long cpuNow=stage==SourceStage.PREPARATION_STARTED?cpuStart:SystemClock.currentThreadTimeMillis();
            sourceTimeline.mark(stage,cpuStart<0 || cpuNow<cpuStart?-1:cpuNow-cpuStart);
        }
        volatile String leaseObservation="NOT_RESERVED",serviceObservation="NOT_OBSERVED";
        volatile long serviceObservedAt;
        volatile String diagnosticService="NOT_OBSERVED";volatile long diagnosticServiceAt;
        final AtomicBoolean serviceQueryPending=new AtomicBoolean();
        final CompletableFuture<Integer> started=new CompletableFuture<>();
        final AtomicBoolean fetching=new AtomicBoolean();
        volatile boolean canceled,retiring,finished,preparing,configuring,canaryWritten;
        volatile int requests;volatile long payload;
        volatile IsolatedTransport gate;
        volatile Snapshot kernel;IBinder binder;IIsolatedOwner ownerEndpoint;
        IResourceOwner observerEndpoint;IIsolatedWorker worker;
        volatile int peerPid,peerUid,observerPid,observerUid;volatile long observerStart,lastSample,sequence,observerPeak,observerCpu;
        volatile boolean observerRetiring,observerNonDumpable,observerPythonLoaded,noChildConfirmed,executed;
        volatile IsolatedLease.Guard guard;boolean canaryIntact=true;volatile int childProtection;volatile int exitSignal=-1,exitCode=-1;volatile int credentialProof;
        ServiceConnection connection;
        volatile boolean bound,connected,binderDead,pythonEntered;
        String instance="";int error=-1,denials;
        RuntimeResult result;
        long samples,peak,cpu,before,address,cpuLimit,resourceBytes,cancelAt=-1,retireAt,cleanupDeadline;
        volatile long procFailureSince=-1;
        Operation(RuntimeRequest request,int mode,long submitted) {this.request=request;this.mode=mode;id=request.id;this.submitted=submitted;trace.mark("SUBMITTED");sourcePhase(SourceStage.SUBMITTED);}
        public CompletableFuture<Outcome> completion() {return notification(future);}
        public CompletableFuture<Integer> whenPythonStarted() {return notification(started);}
        /** Blocking waits belong off the main thread and do not depend on notification dispatch. */
        public Future<Outcome> outcomeSignal() {return new ReadOnlySignal<>(future);}
        public Future<Integer> pythonStartedSignal() {return new ReadOnlySignal<>(started);}
        public boolean cancel() {
            synchronized(IsolatedRuntime.this) {
                if(finished || retiring)return false;
                if(!canceled) {canceled=true;cancelAt=SystemClock.elapsedRealtime();}
            }
            supervisor.post(()->retire(this,RuntimeResult.CANCELED));return true;
        }
    }
    private <T> CompletableFuture<T> notification(CompletableFuture<T> source) {
        // Keep user continuations off the supervisor; callers waiting for the
        // actual result use read-only signals, not these asynchronously copied views.
        return notificationExecutor==null?source.thenApplyAsync(v->v):source.thenApplyAsync(v->v,notificationExecutor);
    }
    public static final class Outcome {
        private final IsolatedTransport transport;
        /** Snapshot from this exact operation, off the supervisor; never a mutable global 'latest' pointer. */
        public JSONObject transportEvidence() throws Exception {return transport==null?null:transport.evidence();}
        public final RuntimeResult result;
        public final int workerPid,workerUid,observerPid,observerUid,securityDenials,requests;
        public final long observerStartTicks,observerPeakRssBytes,observerCpuTicks;
        public final boolean observerPythonLoaded,observerNonDumpable,ownerCanaryIntact;public final int childProtection,workerExitSignal,workerExitCode,credentialDenialProof;
        public final String instance;
        public final boolean deathConfirmed,pythonEntered;
        public final long startTicks,samples,peakRssBytes,cpuTicks,observedCpuMs,virtualBefore,addressLimit,cpuLimit;
        public final long elapsedMs,retireToExitMs,cancelToExitMs,payloadBytes,resourceInputBytes;
        Outcome(Operation o,boolean dead) {
            transport=o.gate;
            result=o.result!=null && o.error==o.result.error?o.result:new RuntimeResult(o.id,o.error);
            workerPid=o.kernel==null?0:o.kernel.pid;workerUid=o.kernel==null?-1:o.kernel.uid;
            startTicks=o.kernel==null?0:o.kernel.start;instance=o.instance;securityDenials=o.denials;
            observerPid=o.observerPid;observerUid=o.observerUid;observerStartTicks=o.observerStart;
            observerPeakRssBytes=o.observerPeak;observerCpuTicks=o.observerCpu;observerPythonLoaded=o.observerPythonLoaded;
            observerNonDumpable=o.observerNonDumpable;ownerCanaryIntact=o.canaryIntact;childProtection=o.childProtection;workerExitSignal=o.exitSignal;workerExitCode=o.exitCode;credentialDenialProof=o.credentialProof;
            deathConfirmed=dead;pythonEntered=o.pythonEntered;samples=o.samples;peakRssBytes=o.peak;
            cpuTicks=o.cpu;observedCpuMs=o.cpu*1000/ProcessIdentity.CLOCK_TICKS;
            virtualBefore=o.before;addressLimit=o.address;cpuLimit=o.cpuLimit;
            long now=SystemClock.elapsedRealtime();elapsedMs=now-o.submitted;
            retireToExitMs=now-o.retireAt;cancelToExitMs=o.cancelAt<0?-1:now-o.cancelAt;
            requests=o.requests;payloadBytes=o.payload;resourceInputBytes=o.resourceBytes;
        }
    }
    public Operation analyzeSource(String url,long timeoutMs) {
        if(sourceTransport==null)throw new IllegalStateException("SOURCE_TRANSPORT_REQUIRED");
        return submit(RuntimeRequest.SOURCE_ANALYZE,url,RuntimeRequest.CA_OWN,timeoutMs,RuntimeRequest.MAX_RSS,IsolatedInput.NORMAL);
    }
    public Operation submit(int operation,String url,int ca,long timeoutMs) {
        if(operation==RuntimeRequest.SOURCE_ANALYZE)throw new IllegalArgumentException("USE_SOURCE_ENTRYPOINT");
        return submit(operation,url,ca,timeoutMs,RuntimeRequest.MAX_RSS,IsolatedInput.NORMAL);
    }
    synchronized Operation submit(int operation,String url,int ca,long timeoutMs,long rss,int mode) {
        long now=SystemClock.elapsedRealtime();
        if(timeoutMs<100 || timeoutMs>NativeRuntime.MAX_DEADLINE_MS || mode<0 || mode>IsolatedInput.PLATFORM_CREDENTIAL)
            throw new IllegalArgumentException("LAB_BOUNDS");
        Operation o=new Operation(new RuntimeRequest(UUID.randomUUID().toString(),operation,url,ca,now+timeoutMs,rss,RuntimeRequest.MAX_HEADROOM),mode,now);
        synchronized(IsolatedLease.COORDINATOR) {
        if(lease.uncertain()) {
            o.error=RuntimeResult.CLEANUP_FAILED;o.retireAt=now;o.finished=true;o.leaseObservation="UNCERTAIN";o.trace.mark("COMPLETED");o.future.complete(new Outcome(o,false));return o;
        }
        if(closed || active!=null || !LEASE.compareAndSet(false,true)) {
            o.error=RuntimeResult.BUSY;o.retireAt=now;o.finished=true;o.trace.mark("COMPLETED");o.future.complete(new Outcome(o,true));return o;
        }
        active=o;LIVE=o;o.preparing=true;supervisor.post(()->sample(o));
        preparation.execute(()->prepare(o));return o;
        }
    }
    private void prepare(Operation o) {
        // Capture a baseline on this operation's preparation executor only.
        long cpuStart=o.request.operation==RuntimeRequest.SOURCE_ANALYZE?SystemClock.currentThreadTimeMillis():0;
        o.preparationPhase(SourceStage.PREPARATION_STARTED,cpuStart);
        IsolatedInput input=null;IsolatedTransport gate=null;
        try {
            try(FileOutputStream out=context.openFileOutput("isolated-owner-canary",Context.MODE_PRIVATE)) {
                out.write(("owner-only-"+o.id).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            }
            o.canaryWritten=true;
            o.guard=lease.createGuard(o.id);o.leaseObservation="GUARD_CREATED";
            o.preparationPhase(SourceStage.GUARD_READY,cpuStart);
            boolean traceResources=o.request.operation==RuntimeRequest.SOURCE_ANALYZE && Build.VERSION.SDK_INT>=29 && Trace.isEnabled();
            if(traceResources)Trace.beginSection("TheKaiN prepare "+o.id);
            try {
                input=IsolatedResources.prepare(context,o.request,o.mode,fixtureHome,o.guard,()->o.canceled || o.retiring,
                    stage->o.preparationPhase(stage,cpuStart));
            }finally {
                if(traceResources)Trace.endSection();
            }
            o.preparationPhase(SourceStage.RESOURCES_READY,cpuStart);
            if(o.canceled || o.retiring)throw new IOException("RESOURCE_RETIRED");
            // Counters and all HTTPS IO belong to the trusted owner, not the isolated UID.
            gate=o.request.operation==RuntimeRequest.SOURCE_ANALYZE
                ?sourceTransport.create(context,o.request,(requests,bytes)->{o.requests=requests;o.payload=bytes;})
                :new ChildNetworkGate(o.request,new IRuntimeCallback.Stub() {
                public boolean ready(String id,String instance,long ticks) {return false;}
                public void phase(String id,int phase) { }
                public void limits(String id,long before,long limit,long cpu) { }
                public void completed(RuntimeResult result) { }
                public void network(String id,int requests,long bytes) {o.requests=requests;o.payload=bytes;}
            },fixtureHome==null?RuntimeAssets.prepare(context):fixtureHome);
            o.sourcePhase(SourceStage.NETWORK_CLIENT_CREATED);
            IsolatedInput prepared=input;IsolatedTransport transport=gate;
            supervisor.post(()->{o.gate=transport;o.resourceBytes=prepared.bytes;o.preparing=false;
                if(!current(o) || o.retiring) {prepared.close();transport.close();return;}
                try {lease.reserve(o.id,o.guard);o.leaseObservation="RESERVED";bind(o,prepared);}
                catch(Exception e) {prepared.close();retire(o,RuntimeResult.IPC_ERROR);}
            });
        }catch(Exception e) {
            if(input==null)o.preparationPhase(SourceStage.PREPARATION_INTERRUPTED,cpuStart);
            if(input!=null)input.close();if(o.guard!=null)o.guard.close();if(gate!=null)gate.close();
            supervisor.post(()->{o.preparing=false;if(current(o) && !o.retiring)retire(o,RuntimeResult.INVALID_REQUEST);});
        }
    }
    private synchronized boolean current(Operation o) {return active==o && !o.finished;}
    private static final class Snapshot {
        final int pid,uid;final long start;final boolean dead;
        Snapshot(int pid,int uid,long start,boolean dead) {this.pid=pid;this.uid=uid;this.start=start;this.dead=dead;}
    }
    private boolean observerSender(Operation o,String cap) {
        return current(o) && o.id.equals(cap) && Binder.getCallingPid()==o.observerPid && Binder.getCallingUid()==o.observerUid;
    }
    private IResourceOwner observerCallback(Operation o) {
        return new IResourceOwner.Stub() {
            public boolean ready(String cap,long start,boolean nonDumpable) {
                synchronized(IsolatedRuntime.this) {
                    int pid=Binder.getCallingPid(),uid=Binder.getCallingUid();
                    if(!current(o) || o.observerPid!=0 || !o.id.equals(cap) || start<=0 || !nonDumpable
                            || pid<=0 || pid==android.os.Process.myPid() || uid==android.os.Process.myUid() || uid%100000<90000)return false;
                    o.observerPid=pid;o.observerUid=uid;o.observerStart=start;o.observerNonDumpable=nonDumpable;o.sourcePhase(SourceStage.SUPERVISOR_AUTHENTICATED);return true;
                }
            }
            public boolean sample(String cap,long sequence,long measuredAt,int pid,int uid,long start,long cpu,long rss,long vm,
                    boolean dead,long observerRss,long observerCpu,boolean pythonLoaded,int childProtection,int exitSignal,int exitCode) {
                synchronized(IsolatedRuntime.this) {
                    long now=SystemClock.elapsedRealtime();
                    if(observerSender(o,cap) && pythonLoaded) {o.observerPythonLoaded=true;return false;}
                    if(!observerSender(o,cap) || o.observerRetiring || pid!=o.peerPid || uid!=o.peerUid
                            || start<=0 || sequence!=o.sequence+1 || measuredAt>now || now-measuredAt>1000
                            || pythonLoaded || (childProtection!=0 && childProtection!=255) || observerRss<=0 || observerCpu<0
                            || (o.kernel!=null && (start!=o.kernel.start || o.kernel.dead)))return false;
                    if(exitSignal< -1 || exitSignal>64 || exitCode< -1 || exitCode>255 || (!dead && (exitSignal!=-1 || exitCode!=-1)))return false;
                    if(dead) {o.exitSignal=exitSignal;o.exitCode=exitCode;
                        if(o.mode==IsolatedInput.PLATFORM_CREDENTIAL && exitSignal==android.system.OsConstants.SIGSYS && o.credentialProof==0)o.credentialProof=3;
                    }
                    if(!dead && (rss<=0 || vm<=0 || cpu<0))return false;
                    o.childProtection=Math.max(o.childProtection,childProtection);o.sequence=sequence;o.lastSample=measuredAt;o.procFailureSince=-1;
                    o.kernel=new Snapshot(pid,uid,start,dead);
                    o.observerPeak=Math.max(o.observerPeak,observerRss);o.observerCpu=Math.max(o.observerCpu,observerCpu);
                    if(!dead) {o.samples++;o.peak=Math.max(o.peak,rss);o.cpu=Math.max(o.cpu,cpu);}
                    if(!o.retiring && (dead || rss>o.request.rssLimit))
                        supervisor.post(()->retire(o,dead?RuntimeResult.WORKER_DIED:RuntimeResult.MEMORY_LIMIT));
                    return true;
                }
            }
            public void idle(String cap) {
                synchronized(IsolatedRuntime.this) {if(observerSender(o,cap) && o.kernel==null)o.noChildConfirmed=true;}
            }
            public void failed(String cap) {
                synchronized(IsolatedRuntime.this) {
                    if(observerSender(o,cap) && o.procFailureSince<0)o.procFailureSince=SystemClock.elapsedRealtime();
                }
            }
        };
    }
    private void bind(Operation o,IsolatedInput input) {
        o.sourcePhase(SourceStage.BIND_REQUESTED);
        // Keep pending descriptors owned even if binding fails or the callback never arrives.
        oInput.put(o,input);
        o.connection=new ServiceConnection() {
            public void onServiceConnected(ComponentName component,IBinder binder) {
                supervisor.post(()->{
                    o.connected=true;o.binder=binder;o.sourcePhase(SourceStage.SERVICE_CONNECTED);
                    try {
                        binder.linkToDeath(()->supervisor.post(()->{o.binderDead=true;if(current(o) && !o.retiring)retire(o,RuntimeResult.WORKER_DIED);}),0);
                        if(current(o) && !o.retiring) {
                            o.ownerEndpoint=callback(o);o.observerEndpoint=observerCallback(o);
                            o.worker=IIsolatedWorker.Stub.asInterface(binder);o.executed=true;o.worker.execute(input,o.ownerEndpoint,o.observerEndpoint);
                            supervisor.postDelayed(()->{
                                if(current(o) && !o.retiring && o.kernel==null)retire(o,RuntimeResult.IPC_ERROR);
                            },3000);
                        }
                    }catch(Exception e) {if(current(o) && !o.retiring)retire(o,RuntimeResult.IPC_ERROR);}
                    finally {input.close();oInput.remove(o);}
                });
            }
            public void onServiceDisconnected(ComponentName component) {supervisor.post(()->{o.binderDead=true;if(current(o) && !o.retiring)retire(o,RuntimeResult.WORKER_DIED);});}
            public void onBindingDied(ComponentName component) {onServiceDisconnected(component);}
            public void onNullBinding(ComponentName component) {input.close();supervisor.post(()->retire(o,RuntimeResult.IPC_ERROR));}
        };
        try {
            o.bound=context.bindService(new Intent(context,IsolatedRuntimeService.class),o.connection,Context.BIND_AUTO_CREATE);
            if(!o.bound) {input.close();retire(o,RuntimeResult.IPC_ERROR);}
        }catch(RuntimeException e) {input.close();retire(o,RuntimeResult.IPC_ERROR);}
    }
    private final Map<Operation,IsolatedInput> oInput=new HashMap<>();
    private synchronized boolean sender(Operation o,String capability) {
        return current(o) && !o.retiring && !o.canceled && o.observerPid>0 && o.id.equals(capability)
            && Binder.getCallingPid()==o.observerPid && Binder.getCallingUid()==o.observerUid;
    }
    private IIsolatedOwner callback(Operation o) {
        return new IIsolatedOwner.Stub() {
            @Override public boolean ready(String capability,String instance,int childPid) {
                synchronized(IsolatedRuntime.this) {
                    if(!sender(o,capability) || o.peerPid!=0 || childPid<=0 || childPid==o.observerPid || childPid==android.os.Process.myPid()
                            || instance==null || !instance.matches("[0-9a-f-]{36}"))return false;
                    o.peerPid=childPid;o.peerUid=o.observerUid;o.instance=instance;o.sourcePhase(SourceStage.CHILD_ANNOUNCED);return true;
                }
            }
            @Override public void phase(String capability) {
                synchronized(IsolatedRuntime.this) {if(sender(o,capability) && o.kernel!=null && o.childProtection==255) {o.pythonEntered=true;o.trace.mark("STARTED");o.sourcePhase(SourceStage.PYTHON_ENTERED);o.started.complete(o.kernel.pid);}}
            }
            @Override public boolean limits(String capability,long before,long address,long cpu,int childProtection) {
                synchronized(IsolatedRuntime.this) {
                    if(!sender(o,capability) || o.kernel==null)return false;
                    if(before<=0 || address!=before+o.request.virtualHeadroom || cpu<=0 || cpu>64 || childProtection!=255) {
                        supervisor.post(()->retire(o,RuntimeResult.IPC_ERROR));return false;
                    }
                }
                // fsync is outside the Runtime monitor: UI cancellation must remain responsive.
                if(!lease.arm(o.id)) {supervisor.post(()->retire(o,RuntimeResult.IPC_ERROR));return false;}
                o.leaseObservation="ARMED";
                synchronized(IsolatedRuntime.this) {
                    if(!sender(o,capability))return false;
                    o.before=before;o.address=address;o.cpuLimit=cpu;o.childProtection=childProtection;o.sourcePhase(SourceStage.LIMITS_ARMED);return true;
                }
            }
            @Override public IsolatedReply fetch(String capability,String url,String method) {
                if(!sender(o,capability) || o.kernel==null || o.gate==null)return new IsolatedReply(RuntimeResult.IPC_ERROR,null);
                if(SystemClock.elapsedRealtime()>=o.request.deadline)return new IsolatedReply(RuntimeResult.TIMEOUT,null);
                if(!("GET".equals(method)||"HEAD".equals(method)))return new IsolatedReply(RuntimeResult.INVALID_REQUEST,null);
                try {if(o.request.operation==RuntimeRequest.SOURCE_ANALYZE)RuntimeRequest.validateSourceUrl(url);else RuntimeRequest.validateUrl(url);
                    if(o.request.url==null || o.request.operation!=RuntimeRequest.SOURCE_ANALYZE && new java.net.URI(url).getPort()!=new java.net.URI(o.request.url).getPort())
                    return new IsolatedReply(RuntimeResult.OUT_OF_SCOPE,null);}
                catch(Exception e) {return new IsolatedReply(RuntimeResult.OUT_OF_SCOPE,null);}
                if(!o.fetching.compareAndSet(false,true))return new IsolatedReply(RuntimeResult.BUSY,null);
                o.sourcePhase(SourceStage.FIRST_FETCH_ENTERED);
                try {
                    IsolatedReply reply=o.gate.reply(url,method);
                    if(!sender(o,capability) || SystemClock.elapsedRealtime()>=o.request.deadline)return new IsolatedReply(RuntimeResult.CANCELED,null);
                    return reply;
                }catch(ChildNetworkGate.Failure e) {return new IsolatedReply(e.code,null);}
                finally {o.sourcePhase(SourceStage.FIRST_FETCH_RETURNED);o.fetching.set(false);}
            }
            @Override public void credentialDenied(String capability,int proof) {
                synchronized(IsolatedRuntime.this) {
                    if(sender(o,capability) && o.mode==IsolatedInput.PLATFORM_CREDENTIAL && !o.pythonEntered && o.childProtection==255
                            && (proof==1 || proof==2) && o.credentialProof==0)o.credentialProof=proof;
                }
            }
            @Override public void completed(String capability,RuntimeResult result,int denials) {
                java.util.function.Consumer<Operation> probe=protocolRefusalProbe;
                if(probe!=null && o.mode==IsolatedInput.CHILD_FRAME && o.request.operation==RuntimeRequest.PROBE
                        && result!=null && o.id.equals(result.id) && result.error==RuntimeResult.IPC_ERROR) {
                    synchronized(IsolatedRuntime.this) {if(!sender(o,capability) || o.result!=null)return;}
                    // Outside the Runtime monitor: authenticated kernel samples must still progress.
                    probe.accept(o);
                }
                synchronized(IsolatedRuntime.this) {
                    if(!sender(o,capability) || o.result!=null)return;
                    try {
                        if(result==null || !o.id.equals(result.id) || denials<0 || denials>255)throw new IllegalArgumentException();
                        result.validate();
                        if(result.error==RuntimeResult.OK && o.request.operation==RuntimeRequest.SOURCE_ANALYZE) {
                            if(result.analysis==null || !java.net.URI.create(o.request.url).getHost().equals(result.analysis.host))throw new IllegalArgumentException("SOURCE_RESULT_REQUIRED");
                            try {sourceTransport.validate(result.analysis);}catch(Exception invalid) {throw new IllegalArgumentException("SOURCE_RESULT_SCOPE");}
                        }
                        if(result.error==RuntimeResult.OK && (o.childProtection!=255 || !o.observerNonDumpable || o.procFailureSince>=0 || SystemClock.elapsedRealtime()-o.lastSample>1000 || !o.pythonEntered || o.address<=0 || o.cpuLimit<=0
                                || result.pythonCalls!=1 || denials!=(o.mode==IsolatedInput.SECURITY?255:31)))
                            throw new IllegalArgumentException("INCOMPLETE_SUCCESS_PROOF");
                        if(o.gate!=null && o.gate.failure()!=RuntimeResult.OK)result=new RuntimeResult(o.id,o.gate.failure());
                        o.result=result.error==RuntimeResult.OK && o.peak>o.request.rssLimit
                            ?new RuntimeResult(o.id,RuntimeResult.MEMORY_LIMIT):result;o.denials=denials;
                    }catch(RuntimeException e) {o.result=new RuntimeResult(o.id,RuntimeResult.IPC_ERROR);}
                    supervisor.post(()->retire(o,o.result.error));
                }
            }
        };
    }
    private void sample(Operation o) {
        supervisorTick=SystemClock.elapsedRealtime();
        if(!current(o) || o.retiring)return;
        if(o.kernel!=null) {
            if(o.kernel.dead) {retire(o,RuntimeResult.WORKER_DIED);return;}
            if(o.peak>o.request.rssLimit) {retire(o,RuntimeResult.MEMORY_LIMIT);return;}
            long now=SystemClock.elapsedRealtime();
            if(now-o.lastSample>1000 || (o.procFailureSince>=0 && now-o.procFailureSince>=120)) {
                retire(o,RuntimeResult.IPC_ERROR);return;
            }
        }
        if(o.canceled) {retire(o,RuntimeResult.CANCELED);return;}
        if(SystemClock.elapsedRealtime()>=o.request.deadline) {retire(o,RuntimeResult.TIMEOUT);return;}
        supervisor.postDelayed(()->sample(o),SAMPLE);
    }
    private void retire(Operation o,int error) {
        supervisorTick=SystemClock.elapsedRealtime();
        synchronized(this) {
            if(!current(o) || o.retiring)return;o.retiring=true;o.retireAt=SystemClock.elapsedRealtime();
            o.error=o.canceled?RuntimeResult.CANCELED:o.retireAt>=o.request.deadline?RuntimeResult.TIMEOUT:error;
            if(o.retireAt>=o.request.deadline)o.trace.mark("DEADLINE");o.trace.mark("RETIRING");o.sourcePhase(SourceStage.RETIRING);
        }
        // Keep the trusted isolated supervisor alive until it has killed/reaped the native child.
        IsolatedInput pending=oInput.remove(o);if(pending!=null)pending.close();
        if(o.gate!=null)o.gate.close();
        try {if(o.worker!=null)o.worker.retire(o.id);}catch(Exception ignored) { }
        o.cleanupDeadline=SystemClock.elapsedRealtime()+CLEANUP;reap(o);
    }
    void requestDiagnosticServiceObservation(Operation o) {
        if(!o.serviceQueryPending.compareAndSet(false,true))return;
        try {diagnosticQueries.execute(()->{
            String value="UNAVAILABLE";
            try {
                ActivityManager manager=(ActivityManager)context.getSystemService(Context.ACTIVITY_SERVICE);
                List<ActivityManager.RunningServiceInfo> services=manager.getRunningServices(100);
                if(services!=null) {
                    value="ABSENT";
                    for(ActivityManager.RunningServiceInfo info:services)
                        if(info.service!=null && IsolatedRuntimeService.class.getName().equals(info.service.getClassName())) {value="PRESENT";break;}
                }
            }catch(RuntimeException unavailable) { /* explicit unknown, never death proof */ }
            finally {o.diagnosticService=value;o.diagnosticServiceAt=SystemClock.elapsedRealtime();o.serviceQueryPending.set(false);}
        });}catch(RejectedExecutionException busy) {o.serviceQueryPending.set(false);}
    }
    private boolean observedServiceExists(Operation o) {
        // This retains the original conservative decision. Cache its observation,
        // never run a potentially blocking ActivityManager query in a timeout snapshot.
        boolean exists=serviceExists(IsolatedRuntimeService.class);
        o.serviceObservation=exists?"PRESENT_OR_UNAVAILABLE":"ABSENT";
        o.serviceObservedAt=SystemClock.elapsedRealtime();return exists;
    }
    JSONObject diagnosticBeforeSubmit() throws org.json.JSONException {
        Operation value=active;
        JSONObject result=new JSONObject().put("captured_elapsed_ms",SystemClock.elapsedRealtime())
            .put("supervisor_alive",thread.isAlive()).put("supervisor_thread_state",thread.getState().name())
            .put("supervisor_last_tick_elapsed_ms",supervisorTick).put("active_operation_observed",value!=null)
            .put("lease_observation","NOT_READ_FOR_DIAGNOSTICS").put("diagnostic_only",true)
            .put("death_proof_granted_by_snapshot",false);
        if(value!=null)result.put("previous_or_active_operation",diagnosticSnapshot(value));return result;
    }
    JSONObject diagnosticSnapshot(Operation o) throws org.json.JSONException {
        // No Runtime monitor, lease IO, IPC roundtrip or new proof of death here.
        long now=SystemClock.elapsedRealtime();Snapshot kernel=o.kernel;
        JSONObject snapshot=new JSONObject().put("id",o.id).put("operation",o.request.operation).put("mode",o.mode)
            .put("captured_elapsed_ms",now).put("captured_wall_ms",System.currentTimeMillis())
            .put("deadline_elapsed_ms",o.request.deadline).put("deadline_expired",now>=o.request.deadline)
            .put("deadline_lateness_ms",Math.max(0,now-o.request.deadline))
            .put("supervisor_alive",thread.isAlive()).put("supervisor_thread_state",thread.getState().name())
            .put("supervisor_last_tick_elapsed_ms",supervisorTick)
            .put("supervisor_tick_age_ms",Math.max(0,now-supervisorTick))
            .put("binder_connected",o.connected).put("binder_death_observed",o.binderDead)
            .put("binder_present",o.binder!=null).put("binder_alive_cached",o.binder!=null && o.binder.isBinderAlive())
            .put("service_bound",o.bound).put("service_record_observation",o.diagnosticService)
            .put("service_record_observed_elapsed_ms",o.diagnosticServiceAt)
            .put("service_query_pending",o.serviceQueryPending.get())
            .put("retirement_service_observation",o.serviceObservation).put("retirement_service_observed_elapsed_ms",o.serviceObservedAt)
            .put("service_observation_is_current_query",false)
            .put("observer_pid",o.observerPid).put("observer_uid",o.observerUid)
            .put("observer_last_sequence",o.sequence).put("observer_last_sample_elapsed_ms",o.lastSample)
            .put("observer_sample_age_ms",o.lastSample==0?-1:Math.max(0,now-o.lastSample))
            .put("observer_retiring",o.observerRetiring).put("worker_pid",kernel==null?0:kernel.pid)
            .put("worker_death_observed",kernel!=null && kernel.dead).put("python_entered",o.pythonEntered)
            .put("lease_observation",o.leaseObservation).put("guard_known",o.guard!=null)
            .put("guard_device",o.guard==null?0:o.guard.device).put("guard_inode",o.guard==null?0:o.guard.inode)
            .put("preparing",o.preparing).put("configuring",o.configuring).put("fetching",o.fetching.get())
            .put("retiring",o.retiring).put("finished",o.finished).put("runtime_future_done",o.future.isDone())
            .put("cleanup_deadline_elapsed_ms",o.cleanupDeadline).put("transition_log",o.trace.snapshot())
            .put("diagnostic_only",true).put("death_proof_granted_by_snapshot",false);
        return snapshot.put("captured_end_elapsed_ms",SystemClock.elapsedRealtime());
    }
    private boolean serviceExists(Class<?> type) {
        try {
            ActivityManager manager=(ActivityManager)context.getSystemService(Context.ACTIVITY_SERVICE);
            List<ActivityManager.RunningServiceInfo> services=manager.getRunningServices(100);
            if(services==null)return true;
            for(ActivityManager.RunningServiceInfo service:services)
                if(service.service!=null && context.getPackageName().equals(service.service.getPackageName()) && type.getName().equals(service.service.getClassName()))return true;
            return false;
        }catch(RuntimeException e) {return true;}
    }
    private void reap(Operation o) {
        supervisorTick=SystemClock.elapsedRealtime();
        if(!current(o))return;o.trace.mark("CLEANUP");
        boolean kernelDead=o.kernel!=null?o.kernel.dead:(!o.executed || o.observerPid==0 || o.noChildConfirmed);
        if(kernelDead && !o.observerRetiring) {
            o.observerRetiring=true;
            if(o.bound) {try {context.unbindService(o.connection);}catch(RuntimeException ignored){}o.bound=false;}
            try {context.stopService(new Intent(context,IsolatedRuntimeService.class));}catch(RuntimeException ignored){}
        }
        boolean dead=kernelDead && o.observerRetiring && (o.binder==null || o.binderDead || !o.binder.isBinderAlive())
            && !observedServiceExists(o) && !o.preparing && !o.fetching.get() && (o.gate==null || o.gate.terminated());
        // If monitoring is lost, still retire the Service; PDEATHSIG is a fallback, never a substitute for missing proof.
        if(!kernelDead && SystemClock.elapsedRealtime()>=o.cleanupDeadline) {
            if(o.bound) {try {context.unbindService(o.connection);}catch(RuntimeException ignored){}o.bound=false;}
            try {context.stopService(new Intent(context,IsolatedRuntimeService.class));}catch(RuntimeException ignored){}
        }
        if(!dead && SystemClock.elapsedRealtime()<o.cleanupDeadline) {supervisor.postDelayed(()->reap(o),SAMPLE);return;}
        // File IO/atomic fsync runs on the supervisor thread, outside the UI-facing Runtime monitor.
        if(o.canaryWritten)try {
            o.canaryIntact=("owner-only-"+o.id).equals(ProcessIdentity.read(new File(context.getFilesDir(),"isolated-owner-canary").getPath(),128));
        }catch(IOException e) {o.canaryIntact=false;}
        boolean leaseClean=dead && o.canaryIntact && lease.finishKnownDead(o.id,o.guard);
        if(!leaseClean)lease.poison();
        o.leaseObservation=leaseClean?"RELEASED":"UNCERTAIN";
        synchronized(this) {
            if(!leaseClean)o.error=RuntimeResult.CLEANUP_FAILED;
            else if(o.error==0 && SystemClock.elapsedRealtime()>=o.request.deadline)o.error=RuntimeResult.TIMEOUT;
            else if(o.error==0 && o.gate!=null && o.gate.failure()!=RuntimeResult.OK)o.error=o.gate.failure();
            o.finished=true;o.trace.mark("COMPLETED");o.sourcePhase(SourceStage.COMPLETED);Outcome out=new Outcome(o,dead);record(o,out);
            if(leaseClean) {synchronized(IsolatedLease.COORDINATOR) {
                o.ownerEndpoint=null;o.observerEndpoint=null;o.worker=null;active=null;LIVE=null;LEASE.set(false);
            }} // Otherwise uncertainty and admission remain reserved.
            o.started.completeExceptionally(new IllegalStateException("NOT_STARTED"));o.future.complete(out);
            if(closed)thread.quitSafely();
        }
    }
    private void record(Operation o,Outcome r) {
        try {
            JSONObject j=new JSONObject().put("id",o.id).put("operation",o.request.operation).put("mode",o.mode)
                .put("error",r.result.error).put("parent_pid",android.os.Process.myPid()).put("parent_uid",android.os.Process.myUid())
                .put("worker_pid",r.workerPid).put("worker_uid",r.workerUid).put("start_ticks",r.startTicks).put("instance",r.instance)
                .put("python_entered",r.pythonEntered).put("security_denials",r.securityDenials).put("samples",r.samples)
                .put("peak_rss_bytes",r.peakRssBytes).put("rss_limit",o.request.rssLimit).put("cpu_ticks",r.cpuTicks)
                .put("clock_ticks_per_second",ProcessIdentity.CLOCK_TICKS).put("observed_cpu_ms",r.observedCpuMs)
                .put("virtual_before",r.virtualBefore).put("rlimit_as",r.addressLimit).put("rlimit_cpu",r.cpuLimit)
                .put("requests",r.requests).put("payload_bytes",r.payloadBytes).put("death_confirmed",r.deathConfirmed)
                .put("resource_input_bytes",r.resourceInputBytes).put("owner_canary_intact",r.ownerCanaryIntact)
                .put("observer_pid",r.observerPid).put("observer_uid",r.observerUid).put("observer_start_ticks",r.observerStartTicks)
                .put("observer_peak_rss_bytes",r.observerPeakRssBytes).put("observer_cpu_ticks",r.observerCpuTicks)
                .put("observer_python_loaded",r.observerPythonLoaded).put("observer_non_dumpable",r.observerNonDumpable).put("child_protection",r.childProtection).put("worker_exit_signal",r.workerExitSignal).put("worker_exit_code",r.workerExitCode).put("credential_denial_proof",r.credentialDenialProof)
                .put("elapsed_ms",r.elapsedMs).put("retire_to_exit_ms",r.retireToExitMs).put("cancel_to_exit_ms",r.cancelToExitMs);
            if(o.request.operation==RuntimeRequest.SOURCE_ANALYZE)j.put("source_timeline",o.sourceTimeline.snapshot());
            File file=new File(context.getFilesDir(),"isolated-evidence.jsonl");
            try(FileOutputStream out=new FileOutputStream(file,file.length()<=1024*1024)) {out.write((j+"\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));}
        }catch(Exception e) {android.util.Log.e("TheKaiNIsolated","EVIDENCE_WRITE_FAILED");}
    }
    public static final class RecoveryOutcome {
        public final int status,previousOwnerPid;public final String operationId;
        public final long elapsedMs,device,inode;
        RecoveryOutcome(IsolatedLease.Recovery result,long elapsed) {
            status=result.status;previousOwnerPid=result.previousOwner;operationId=result.id;
            device=result.device;inode=result.inode;elapsedMs=elapsed;
        }
        public boolean recovered() {return status==IsolatedLease.RECOVERED;}
    }
    public CompletableFuture<RecoveryOutcome> recoverInterruptedWorker() {return notification(recoverInterruptedSource());}
    public Future<RecoveryOutcome> recoverySignal() {return new ReadOnlySignal<>(recoverInterruptedSource());}
    private CompletableFuture<RecoveryOutcome> recoverInterruptedSource() {
        CompletableFuture<RecoveryOutcome> result=new CompletableFuture<>();long started=SystemClock.elapsedRealtime();
        synchronized(this) {
            if(closed || (active!=null && !active.finished)) {
                result.complete(new RecoveryOutcome(new IsolatedLease.Recovery(IsolatedLease.BUSY,"",0,0,0),0));return result;
            }
        }
        if(!supervisor.post(()->{
            IsolatedLease.Recovery recovered;
            synchronized(IsolatedLease.COORDINATOR) {
                Operation previous=LIVE;
                boolean transportDone=previous==null || (previous.finished && !previous.preparing && !previous.fetching.get()
                    && (previous.gate==null || previous.gate.terminated()));
                if(!transportDone || serviceExists(IsolatedRuntimeService.class)) {
                    recovered=new IsolatedLease.Recovery(IsolatedLease.BUSY,"",0,0,0);
                }else {
                    // Reserve admission before deleting a recovered journal; never reset a newly admitted operation's flag.
                    if(lease.uncertain())LEASE.set(true);
                    recovered=lease.recover();
                }
            }
            if(recovered.status==IsolatedLease.RECOVERED) {
                synchronized(IsolatedRuntime.this) {synchronized(IsolatedLease.COORDINATOR) {active=null;LIVE=null;LEASE.set(false);}}
            }
            RecoveryOutcome out=new RecoveryOutcome(recovered,SystemClock.elapsedRealtime()-started);
            try {
                JSONObject proof=new JSONObject().put("status",out.status).put("operation_id",out.operationId)
                    .put("previous_owner_pid",out.previousOwnerPid).put("owner_pid",android.os.Process.myPid())
                    .put("device",out.device).put("inode",out.inode).put("elapsed_ms",out.elapsedMs)
                    .put("kernel_lock_exclusive",out.recovered()).put("old_operation_not_rewritten",true)
                    .put("production_ready",false);
                File file=new File(context.getFilesDir(),"isolated-recovery-evidence.jsonl");
                try(FileOutputStream stream=new FileOutputStream(file,file.length()<=256*1024)) {
                    stream.write((proof+"\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
            }catch(Exception e) {android.util.Log.e("TheKaiNIsolated","RECOVERY_EVIDENCE_FAILED");}
            result.complete(out);
        }))result.completeExceptionally(new IllegalStateException("RECOVERY_OWNER_CLOSED"));
        return result;
    }
    @Override public synchronized void close() {
        closed=true;preparation.shutdownNow();diagnosticQueries.shutdownNow();
        if(active!=null && !active.finished)active.cancel();else supervisor.post(thread::quitSafely);
    }
}
