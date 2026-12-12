package io.github.qizhi.clusterrendertest;

import android.app.*;
import android.content.*;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.util.*;
import java.util.zip.*;
import static io.github.qizhi.clusterrendertest.State.Step;

/**
 * One instrumented run on API 17 or 25. The CI script creates and removes the simulated
 * presentation display while this run is live and answers every MARK handshake.
 */
public class ClusterRenderSmoke extends Instrumentation {
    private boolean restart;
    @Override public void onCreate(Bundle args){
        super.onCreate(args);
        restart=args!=null&&"restart".equals(args.getString("phase"));
        start();
    }
    interface Check{boolean ok()throws Exception;}
    interface Job{void run()throws Exception;}
    static void require(boolean b,String message)throws Exception{if(!b)throw new Exception(message);}
    static void await(Check c,long ms,String description)throws Exception{
        long deadline=SystemClock.elapsedRealtime()+ms;
        do{if(c.ok())return;SystemClock.sleep(100);}while(SystemClock.elapsedRealtime()<deadline);
        throw new Exception("timeout: "+description+" step="+State.current.step+" "+State.current.message
            +" outcome="+State.current.outcome);
    }
    /** Runs on the main thread. A failure there is reported here instead of crashing the app. */
    void main(Job job)throws Exception{
        final Throwable[] failure={null};
        runOnMainSync(()->{try{job.run();}catch(Throwable e){failure[0]=e;}});
        if(failure[0]!=null)throw new Exception("main thread",failure[0]);
    }
    boolean onMain(Check check)throws Exception{
        final boolean[] result={false};
        main(()->result[0]=check.ok());
        return result[0];
    }

    // CI answers "MARK <token>" in the instrumentation stream with this broadcast.
    private static final String SIGNAL="io.github.qizhi.clusterrendertest.SIGNAL";
    private final Object lock=new Object();
    private volatile String waiting="";
    private volatile boolean answered;
    private final BroadcastReceiver receiver=new BroadcastReceiver(){
        @Override public void onReceive(Context context,Intent intent){
            if(!waiting.equals(intent.getStringExtra("token")))return;
            answered=true;
            synchronized(lock){lock.notifyAll();}
        }
    };
    private void handshake(String token)throws Exception{
        synchronized(lock){
            answered=false;
            waiting=token;
            Bundle note=new Bundle();
            note.putString("stream","\nMARK "+token+"\n");
            sendStatus(1,note);
            long end=SystemClock.elapsedRealtime()+150000;
            while(!answered){
                long left=end-SystemClock.elapsedRealtime();
                if(left<=0)throw new Exception("CI did not answer "+token);
                lock.wait(left);
            }
        }
        waitForIdleSync();
    }

    static byte[] bytes(ZipFile z,String name)throws Exception{
        ZipEntry entry=z.getEntry(name);require(entry!=null,"missing "+name);
        try(InputStream in=z.getInputStream(entry);ByteArrayOutputStream out=new ByteArrayOutputStream()){
            MainActivity.copy(in,out,Long.MAX_VALUE);return out.toByteArray();
        }
    }
    static String text(ZipFile z,String name)throws Exception{return new String(bytes(z,name),MainActivity.UTF8);}
    static List<String> lines(ZipFile z,String name)throws Exception{
        List<String> all=new ArrayList<>();
        for(String line:text(z,name).split("\n"))if(!line.isEmpty())all.add(line);
        return all;
    }
    /** Timeline lines of one event. Lines are "wall elapsed event key=value ...". */
    static List<String> event(List<String> timeline,String name){
        List<String> found=new ArrayList<>();
        for(String line:timeline){String[] t=line.split(" ");if(t.length>=3&&t[2].equals(name))found.add(line);}
        return found;
    }
    static void has(List<String> found,String part,String what)throws Exception{
        for(String line:found)if(line.contains(part))return;
        throw new Exception("timeline lacks "+what+": "+part+" in "+found.size()+" lines");
    }
    static Map<String,String> fields(String line){return ReportZip.fields(line.split(" "));}
    static void bump(Map<String,Integer> counts,String outcome){
        Integer old=counts.get(outcome);counts.put(outcome,old==null?1:old+1);
    }

    /** Every entry is listed once and matches its size and SHA-256. */
    static void verify(File f)throws Exception{
        require(f.isFile()&&f.length()>0,"missing ZIP");
        try(ZipFile z=new ZipFile(f)){
            int count=0;
            for(String line:text(z,"SHA256-MANIFEST.txt").split("\n")){
                if(line.startsWith("SHA256")||line.isEmpty())continue;
                String[] p=line.split("  ",3);require(p.length==3,"manifest format");
                ZipEntry entry=z.getEntry(p[2]);require(entry!=null,"missing "+p[2]);
                require(entry.getSize()==Long.parseLong(p[1]),"size "+p[2]);
                try(InputStream in=z.getInputStream(entry)){require(MainActivity.digestStream(in).equals(p[0]),"digest "+p[2]);}
                count++;
            }
            require(count==z.size()-1,"manifest coverage mismatch");
        }
    }

    /** The packed report must say exactly what the live run observed. */
    private void checkReport(ZipFile z,Map<String,Integer> expected,String window,int sdk)throws Exception{
        List<String> timeline=lines(z,"timeline.txt");
        List<String> begun=event(timeline,"session_begin"),ended=event(timeline,"session_end");
        List<String> rendering=event(timeline,"session_rendering");
        require(begun.size()==12&&ended.size()==12,"sessions "+begun.size()+"/"+ended.size());
        Map<String,Integer> seen=new TreeMap<>();
        for(String line:ended)bump(seen,fields(line).get("outcome"));
        require(seen.equals(expected),"timeline outcomes "+seen+" differ from the live run "+expected);
        require(rendering.size()==9,"sessions that reached RENDERING "+rendering.size());
        require(event(timeline,"presentation_first_draw").size()==9,"first draws");

        // Nine sessions drew. On API 17 and 25 the service window is refused and the console's window is used.
        int rejected=0,shown=0;
        for(String line:event(timeline,"presentation_show")){
            boolean service="SERVICE".equals(fields(line).get("mode"));
            if(line.contains("result=rejected")){require(service,"refused window "+line);rejected++;}
            else{
                require(line.contains("result=ok")&&service==window.equals("SERVICE"),"shown window "+line);
                shown++;
            }
        }
        require(shown==9&&rejected==("SERVICE".equals(window)?0:9),"show results "+rejected+" refused, "+shown+" shown");
        for(String line:rendering)require(line.contains("mode="+window),"rendering mode "+line);
        has(event(timeline,"select_display"),"result=auto","automatic selection");
        has(event(timeline,"select_display"),"result=explicit","explicit selection");
        has(event(timeline,"select_display"),"result=NO_PRESENTATION_DISPLAY","empty display set");
        has(event(timeline,"select_display"),"result=AMBIGUOUS_DISPLAY","ambiguous display set");
        has(event(timeline,"select_display"),"result=SELECTED_DISPLAY_UNAVAILABLE","unavailable selection");
        has(event(timeline,"display"),"usable=false excluded=DEFAULT_DISPLAY","main display exclusion");
        require(!event(timeline,"render_sample").isEmpty(),"render samples");
        require(!event(timeline,"display_removed").isEmpty(),"display removal");
        has(event(timeline,"start_ignored"),"reason=session_active","duplicate Start");
        has(event(timeline,"start_refused"),"reason=no_parked_ack","Start without acknowledgement");
        has(event(timeline,"start_refused"),"reason=cancelled_or_stale","cancelled Start");
        require(event(timeline,"presentation_detach").size()==9,"unbalanced detach events");
        for(String line:event(timeline,"display")){
            Map<String,String> d=fields(line);
            require(("display_"+d.get("id")).equals(d.get("name")),"unredacted display");
        }
        require(!event(timeline,"activity_start").isEmpty()&&!event(timeline,"activity_stop").isEmpty(),"console lifecycle");
        for(String unexpected:new String[]{"presentation_release_error","start_error","session_file_error"})
            require(event(timeline,unexpected).isEmpty(),"unexpected "+unexpected);

        // The timeout session ended at its own limit, although a longer duplicate Start arrived.
        boolean timed=false;
        for(String line:ended){
            Map<String,String> f=fields(line);
            if(!"TIMEOUT".equals(f.get("outcome")))continue;
            long total=Long.parseLong(f.get("total_ms"));
            require(total>=15000&&total<=19000,"timeout after "+total+" ms");
            timed=true;
        }
        require(timed,"no timeout recorded");

        List<String> sessions=new ArrayList<>();
        int sessionFiles=0;
        Enumeration<? extends ZipEntry> entries=z.entries();
        while(entries.hasMoreElements()){
            ZipEntry entry=entries.nextElement();
            if(!entry.getName().startsWith("sessions/"))continue;
            sessionFiles++;
            sessions.add(text(z,entry.getName()));
        }
        require(sessionFiles==12,"session files "+sessionFiles);
        Collections.sort(sessions,new Comparator<String>(){
            public int compare(String a,String b){return Integer.compare(index(a),index(b));}
        });
        for(int i=0;i<12;i++){
            require(sessions.get(i).contains("index="+(i+1)+"\n")&&sessions.get(i).contains("\noutcome="
                +fields(ended.get(i)).get("outcome")+"\n"),"session file "+(i+1)+" disagrees with the timeline");
        }
        String limit=fields(ended.get(3)).get("outcome").equals("TIMEOUT")?"limit_s=15\n":"";
        require(!limit.isEmpty()&&sessions.get(3).contains(limit),"timeout limit");
        require(sessions.get(1).contains("limit_s=60\n"),"default limit");

        List<String> summary=lines(z,"report-summary.txt");
        has(summary,"status=COMPLETE","complete status");
        has(summary,"sessions=12","session count");
        has(summary,"reached_rendering=9","rendering count");
        has(summary,"outcomes="+ReportZip.counts(expected),"outcome summary");
        has(lines(z,"hardware.txt"),"SDK="+sdk,"SDK");
        List<String> inventory=lines(z,"display-inventory.txt");
        has(inventory,"excluded=DEFAULT_DISPLAY","inventory exclusion");
        has(inventory,"usable=true","usable inventory entry");
        require(z.getEntry("report-complete.txt")!=null&&z.getEntry("README.txt")!=null,"report markers");
        require(z.getEntry("test-payload.bin").getSize()==16*MainActivity.MIB,"test payload");
    }

    private static int index(String session){
        for(String line:session.split("\n"))if(line.startsWith("index="))return Integer.parseInt(line.substring(6));
        throw new IllegalStateException("session without index");
    }

    static Button button(View v,String label){
        if(v instanceof Button&&label.contentEquals(((Button)v).getText()))return (Button)v;
        if(v instanceof ViewGroup){ViewGroup g=(ViewGroup)v;for(int n=0;n<g.getChildCount();n++){Button b=button(g.getChildAt(n),label);if(b!=null)return b;}}
        return null;
    }
    volatile MainActivity resumed;
    @Override public void callActivityOnResume(Activity activity){
        super.callActivityOnResume(activity);
        if(activity instanceof MainActivity)resumed=(MainActivity)activity;
    }
    Button find(String label){return button(resumed.getWindow().getDecorView(),label);}
    boolean enabled(String name){
        final boolean[] result={false};
        runOnMainSync(()->result[0]=find(name)!=null&&find(name).isEnabled());
        return result[0];
    }
    void click(String label)throws Exception{
        await(()->enabled(label),5000,"enable "+label);
        boolean[] clicked={false};
        runOnMainSync(()->clicked[0]=find(label).performClick());
        require(clicked[0],"click "+label);
    }
    /** The session that started from the state "before" ended with this outcome. */
    private static Check result(State before,String outcome){
        return ()->State.current!=before&&State.current.step==Step.IDLE&&outcome.equals(State.current.outcome);
    }
    private static boolean rendering(){return State.current.step==Step.RENDERING;}
    /** RENDERING, attached, accepted by the window manager and drawing on the expected display. */
    private static boolean rendering(int displayId){
        ClusterRenderService.Live live=ClusterRenderService.live;
        return rendering()&&live.displayId==displayId&&live.attached&&live.token&&live.frames>0;
    }
    private boolean start(MainActivity console,int seconds,int displayId)throws Exception{
        final boolean[] ok={false};
        main(()->ok[0]=console.startTest(seconds,displayId));
        return ok[0];
    }
    void step(Step step,int seconds)throws Exception{
        await(()->State.current.step==step||State.current.step==Step.ERROR,seconds*1000L,step.toString());
        require(State.current.step==step,"expected "+step+" got "+State.current.step+" "+State.current.message);
    }
    void monitor(boolean saving)throws Exception{
        long end=SystemClock.elapsedRealtime()+300000;
        int last=-1,changes=0;
        boolean io=false,verify=false;
        while(SystemClock.elapsedRealtime()<end){
            State s=State.current;
            if(s.step==Step.ERROR)throw new IOException(s.message);
            if(!s.busy())break;
            require(!s.canSave()&&s.percent<100,"unlocked or 100 before completion");
            if(s.percent>=0){
                require(s.percent>=last,"progress reversed "+last+" -> "+s.percent);
                if(s.percent>last)changes++;
                last=s.percent;
                if(saving?s.step==Step.EXPORTING&&last>=15:s.step==Step.PACKING)io=true;
                if(saving?s.step==Step.EXPORT_VERIFYING&&last>=47:s.step==Step.VERIFYING)verify=true;
            }
            SystemClock.sleep(5);
        }
        require(io&&verify&&changes>=3,"missing progress: save="+saving+" io="+io+" verify="+verify+" steps="+changes);
        require(State.current.step==(saving?Step.SUCCESS:Step.READY)&&State.current.percent==100,"unfinished "+State.current.message);
        android.util.Log.i("ClusterRender","PROGRESS_PASS save="+saving+" changes="+changes);
    }
    static void fixture(File dir,int mib)throws Exception{
        try(FileOutputStream out=new FileOutputStream(new File(dir,"test-payload.bin"))){
            Random rng=new Random(42);byte[] chunk=new byte[65536];
            for(int i=0;i<mib*16;i++){rng.nextBytes(chunk);out.write(chunk);}
        }
        for(int i=0;i<300;i++)MainActivity.writeFile(new File(dir,"many/part-"+i+".txt"),"test "+i+"\n");
    }
    static File publicExport(File src)throws Exception{
        File dst=new File(State.current.destination.split("\n",2)[0]);
        require(dst.getParentFile().getCanonicalFile().equals(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).getCanonicalFile()),"not public Download");
        String hash=MainActivity.digest(dst);
        require(dst.length()==src.length()&&hash.equals(MainActivity.digest(src)),"export digest");
        require(State.current.destination.contains(hash),"missing displayed digest");
        return dst;
    }
    private void captureUi(String name)throws Exception{
        // Diagnostic evidence from the emulator's own Activity only.
        final android.graphics.Bitmap[] shot=new android.graphics.Bitmap[1];
        runOnMainSync(()->{
            View view=resumed.getWindow().getDecorView();
            shot[0]=android.graphics.Bitmap.createBitmap(view.getWidth(),view.getHeight(),android.graphics.Bitmap.Config.ARGB_8888);
            view.draw(new android.graphics.Canvas(shot[0]));
        });
        File sandbox=getTargetContext().getExternalFilesDir(null);
        require(sandbox!=null,"screenshot directory");
        File file=new File(sandbox,name+".png");
        try(FileOutputStream output=new FileOutputStream(file)){
            require(shot[0].compress(android.graphics.Bitmap.CompressFormat.PNG,100,output),"screenshot");
        }finally{shot[0].recycle();}
    }
    private void resumeConsole(Context c)throws Exception{
        // The console is singleTask: bring the same instance back, never a second one.
        c.startActivity(new Intent(c,MainActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
        await(()->onMain(()->resumed!=null&&resumed.hasWindowFocus()),20000,"console resumed");
    }

    @Override public void onStart(){
        Bundle out=new Bundle();
        String background="none",window="none";
        Map<String,Integer> outcomes=new TreeMap<>();
        try{
            Context c=getTargetContext();
            c.registerReceiver(receiver,new IntentFilter(SIGNAL));
            MainActivity first=(MainActivity)startActivitySync(new Intent(c,MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            waitForIdleSync();
            if(restart){
                // A fresh instrumentation process inherits the prior run's unpacked report only.
                require(State.current.step==Step.ERROR&&State.current.directory!=null
                    &&new File(State.current.directory,"timeline.txt").isFile(),"missing recoverable report");
                require(onMain(()->!((CheckBox)first.findViewById(MainActivity.ID_PARKED)).isChecked()),
                    "parked acknowledgement persisted");
                require(first.candidateCount()==1&&State.requestId()==0,"unexpected restart environment");
                State restored=State.current;
                c.startService(new Intent(c,ClusterRenderService.class).setAction(ClusterRenderService.ACTION_START)
                    .putExtra("request",123L).putExtra("ack",true).putExtra("display",-1)
                    .putExtra("expected",first.candidateIds()[0]));
                SystemClock.sleep(2000);
                require(State.current==restored&&ClusterRenderService.constructed==0
                    &&!ClusterRenderService.sessionOpen(),"unexpected restart or stale Start accepted");
                click(PACK);
                step(Step.READY,60);
                verify(MainActivity.report(restored.directory));
                c.unregisterReceiver(receiver);
                out.putString("stream","\nRESTART_PASS API="+Build.VERSION.SDK_INT+" idle stale-refused repacked\n");
                finish(Activity.RESULT_OK,out);
                return;
            }
            require(!enabled(DOWNLOAD)&&!enabled(USB)&&!enabled(STOP)&&enabled(START),"initial controls");
            require(onMain(()->((Spinner)first.findViewById(MainActivity.ID_DURATION))
                .getSelectedItemPosition()==2),"default duration");
            require(!new ClusterPresentation.Snapshot(true,true,true,1,View.GONE,800,480).drawn(),
                "hidden first frame accepted");
            // Start without the parked acknowledgement opens nothing.
            main(()->{first.setParked(false);first.requestStart();});
            SystemClock.sleep(600);
            require(first.confirmations==0&&State.current.step==Step.IDLE,"Start without acknowledgement");
            main(()->first.setParked(true));

            // 1. No presentation display: refuse and create no window.
            handshake("nodisplay");
            await(()->first.candidateCount()==0,30000,"no presentation display");
            int made=ClusterRenderService.constructed;
            State before=State.current;
            require(start(first,60,-1),"start refused");
            await(result(before,"NO_PRESENTATION_DISPLAY"),20000,"no display");
            require(ClusterRenderService.constructed==made,"window created without a display");
            require(!ClusterRenderService.sessionOpen()&&State.current.directory!=null,"session left open");
            bump(outcomes,"NO_PRESENTATION_DISPLAY");
            // The service repeats the acknowledgement check even when it is started directly.
            c.startService(new Intent(c,ClusterRenderService.class).setAction(ClusterRenderService.ACTION_START)
                .putExtra("duration",60));
            SystemClock.sleep(1500);
            require(State.current.step==Step.IDLE&&!ClusterRenderService.sessionOpen()
                &&ClusterRenderService.constructed==made,"Start without acknowledgement accepted");

            // 2. One presentation display: start from the console, render, stop.
            handshake("add1");
            await(()->first.candidateCount()==1,30000,"one presentation display");
            int[] ids=first.candidateIds();
            require(ids[0]!=0,"main display offered as target");
            // Both taps occur in one main-loop turn, before the service can receive Start.
            State old=State.current;
            main(()->{
                require(first.startTest(60,-1)&&State.current.step==Step.STARTING,"pending Start");
                require(!first.startTest(60,-1),"pending Start replaced");
                first.rebuild();
                require(State.current.step==Step.STARTING,"pack while starting");
                first.requestStop();
                require(State.current==old,"Stop did not revoke pending Start");
            });
            SystemClock.sleep(1000);
            require(State.current==old&&!ClusterRenderService.sessionOpen()
                &&ClusterRenderService.constructed==made,"cancelled Start revived");
            handshake("baseline");
            main(first::requestStart);
            require(onMain(()->first.pendingDialog!=null&&first.pendingDialog.isShowing()),"confirmation missing");
            main(()->first.pendingDialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick());
            await(()->rendering(ids[0]),15000,"rendering");
            window=ClusterRenderService.live.mode;
            int opened=ClusterRenderService.constructed;
            int confirmations=first.confirmations;
            main(()->first.requestStart());
            require(first.confirmations==confirmations,"a second Start opened a dialog");
            require(!enabled(START)&&enabled(STOP),"controls while rendering");
            handshake("render");
            long frames=ClusterRenderService.live.frames;
            SystemClock.sleep(3000);
            require(ClusterRenderService.live.frames>frames,"frames did not advance");
            before=State.current;
            click(STOP);
            await(result(before,"USER_STOP"),10000,"user stop");
            require(!ClusterRenderService.live.attached&&ClusterRenderService.constructed==opened,"window kept after stop");
            bump(outcomes,"USER_STOP");
            handshake("stopped");

            // 3. Background: either the window is independent, or the limitation is recorded.
            before=State.current;
            require(start(first,60,-1),"second start refused");
            await(()->rendering(ids[0]),15000,"rendering again");
            frames=ClusterRenderService.live.frames;
            main(()->resumed.moveTaskToBack(true));
            long limit=SystemClock.elapsedRealtime()+8000;
            // Dismissal can complete on a later main-loop turn. STOPPING is not the outcome.
            while((rendering()||State.current.step==Step.STOPPING)&&SystemClock.elapsedRealtime()<limit)
                SystemClock.sleep(100);
            if(rendering()){
                await(()->ClusterRenderService.owner==null,10000,"console still started");
                SystemClock.sleep(3000);
                require(rendering()&&ClusterRenderService.live.frames>=frames+2,"no frames in the background");
                background="independent";
            }else{
                require(State.current.step==Step.IDLE&&"WINDOW_HIDDEN".equals(State.current.outcome)
                    &&!ClusterRenderService.sessionOpen()&&!ClusterRenderService.live.attached
                    &&ClusterRenderService.detachedCount==2,
                    "ended in the background: "+State.current.outcome+" "+State.current.message);
                background="hidden";
                bump(outcomes,"WINDOW_HIDDEN");
            }
            handshake("background");
            resumeConsole(c);
            if(background.equals("independent")){
                before=State.current;
                click(STOP);
                await(result(before,"USER_STOP"),10000,"stop after the background");
                bump(outcomes,"USER_STOP");
            }

            // 4. Hard timeout. A duplicate Start during the session changes nothing.
            before=State.current;
            require(start(first,15,-1),"start before the timeout refused");
            await(()->rendering(ids[0]),15000,"rendering before the timeout");
            SystemClock.sleep(2000);
            c.startService(new Intent(c,ClusterRenderService.class).setAction(ClusterRenderService.ACTION_START)
                .putExtra("duration",120).putExtra("display",-1).putExtra("ack",true));
            c.startService(new Intent(c,ClusterRenderService.class).setAction(ClusterRenderService.ACTION_STOP)
                .putExtra("request",State.requestId()-1));
            SystemClock.sleep(500);
            require(rendering(),"duplicate Start or stale Stop disturbed the session");
            await(result(before,"TIMEOUT"),25000,"timeout");
            bump(outcomes,"TIMEOUT");

            // 5. Display removal ends the session. Re-adding a display does not restart it.
            before=State.current;
            require(start(first,120,-1),"start before removal refused");
            await(()->rendering(ids[0]),15000,"rendering before removal");
            int beforeRemoval=ClusterRenderService.constructed;
            handshake("remove");
            await(()->!rendering()&&State.current.step==Step.IDLE,20000,"display removed");
            String removed=State.current.outcome;
            require(removed.equals("DISPLAY_REMOVED")||removed.equals("DETACHED"),"removal outcome "+removed);
            require(!ClusterRenderService.sessionOpen()&&!ClusterRenderService.live.attached,"window kept after removal");
            bump(outcomes,removed);
            handshake("readd");
            await(()->first.candidateCount()==1&&first.candidateIds()[0]!=ids[0],30000,"re-added display");
            SystemClock.sleep(3000);
            require(State.current.step==Step.IDLE&&ClusterRenderService.constructed==beforeRemoval,"display was reacquired");

            // 6. Repeated explicit Start/Stop.
            for(int n=0;n<3;n++){
                before=State.current;
                require(start(first,60,-1),"repeat Start refused");
                await(()->rendering(),15000,"repeat rendering");
                SystemClock.sleep(700);
                click(STOP);
                await(result(before,"USER_STOP"),10000,"repeat stop");
                bump(outcomes,"USER_STOP");
            }

            // 7. Two presentation displays are ambiguous until one is chosen.
            handshake("multi");
            await(()->first.candidateCount()==2,30000,"two presentation displays");
            int[] both=first.candidateIds();
            int beforeAmbiguity=ClusterRenderService.constructed;
            before=State.current;
            require(start(first,60,-1),"ambiguous Start refused");
            await(result(before,"AMBIGUOUS_DISPLAY"),20000,"ambiguous");
            require(ClusterRenderService.constructed==beforeAmbiguity,"window created for an ambiguous display set");
            bump(outcomes,"AMBIGUOUS_DISPLAY");
            before=State.current;
            await(()->onMain(()->((Spinner)first.findViewById(MainActivity.ID_DISPLAY)).getCount()==3),
                5000,"idle display list refresh");
            main(()->{
                ((Spinner)first.findViewById(MainActivity.ID_DISPLAY)).setSelection(1);
                require(first.selectedDisplay()==both[0],"wrong spinner mapping");
                first.requestStart();
            });
            main(()->first.pendingDialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick());
            await(()->rendering(both[0]),15000,"rendering to the chosen display");
            handshake("explicit");
            SystemClock.sleep(1500);
            click(STOP);
            await(result(before,"USER_STOP"),10000,"stop the chosen display");
            bump(outcomes,"USER_STOP");
            int settled=ClusterRenderService.constructed;
            before=State.current;
            require(start(first,60,999),"unavailable Start refused");
            await(result(before,"SELECTED_DISPLAY_UNAVAILABLE"),20000,"unavailable display");
            require(ClusterRenderService.constructed==settled,"window created for an unavailable display");
            bump(outcomes,"SELECTED_DISPLAY_UNAVAILABLE");
            main(()->{
                ((Spinner)first.findViewById(MainActivity.ID_DISPLAY)).setSelection(2);
                require(first.selectedDisplay()==both[1],"second display not selected");
                first.requestStart();
                require(first.pendingDialog.isShowing(),"missing second confirmation");
            });
            handshake("single");
            await(()->first.candidateCount()==1&&first.candidateIds()[0]!=both[1],30000,"selected display gone");
            await(()->onMain(()->String.valueOf(((Spinner)first.findViewById(MainActivity.ID_DISPLAY))
                .getSelectedItem()).contains("已断开")),5000,"disconnected selection lost");
            State idle=State.current;
            main(()->{
                require(first.selectedDisplay()==both[1]&&first.pendingDialog.isShowing(),"stale selection remapped");
                first.pendingDialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            });
            SystemClock.sleep(1000);
            require(State.current==idle&&ClusterRenderService.constructed==settled,"stale confirmation accepted");
            main(()->((Spinner)first.findViewById(MainActivity.ID_DISPLAY)).setSelection(0));

            // 8. A destroyed service never leaves its window behind.
            before=State.current;
            require(start(first,120,-1),"Start before destruction refused");
            await(()->rendering(),15000,"rendering before destruction");
            c.stopService(new Intent(c,ClusterRenderService.class));
            await(result(before,"SERVICE_DESTROYED"),15000,"service destroyed");
            require(!ClusterRenderService.sessionOpen()&&!ClusterRenderService.live.attached,"session survived its service");
            bump(outcomes,"SERVICE_DESTROYED");
            require(ClusterRenderService.detachedCount==9,"missing actual view detach");

            // 9. Pack, then export the report to the public Download folder.
            File dir=State.current.directory;
            require(dir!=null&&dir.isDirectory(),"report directory");
            captureUi("console");
            fixture(dir,16);
            click(PACK);
            require(!enabled(START)&&!enabled(DOWNLOAD)&&!enabled(PACK),"controls while packing");
            monitor(false);
            File report=MainActivity.report(dir);
            verify(report);
            try(ZipFile z=new ZipFile(report)){checkReport(z,outcomes,window,Build.VERSION.SDK_INT);}
            click(USB);
            step(Step.ERROR,20);
            require(State.current.canSave()&&State.current.destination.isEmpty(),"USB false positive");
            click(DOWNLOAD);
            require(!enabled(START)&&!enabled(STOP)&&!enabled(DOWNLOAD)&&!enabled(USB),"controls while saving");
            monitor(true);
            File saved=publicExport(report);
            await(()->enabled(DOWNLOAD),5000,"saved report controls");
            captureUi("saved");
            require(saved.getName().equals(report.getName()),"unexpected file name");
            verify(saved);
            String hash=MainActivity.digest(saved);
            click(DOWNLOAD);
            step(Step.SUCCESS,300);
            File second=publicExport(report);
            require(!second.equals(saved)&&hash.equals(MainActivity.digest(saved)),"previous export changed");
            try(RandomAccessFile broken=new RandomAccessFile(report,"rw")){broken.setLength(report.length()-22);}
            click(DOWNLOAD);
            step(Step.ERROR,60);
            require(!State.current.canSave()&&State.current.percent!=100,"accepted corrupt source");
            click(PACK);
            step(Step.READY,300);
            verify(report);

            // 10. A later session opens a new report. The packed one stays closed.
            before=State.current;
            require(start(first,60,-1),"Start after packing refused");
            await(()->rendering(),15000,"rendering after packing");
            File next=State.current.directory;
            require(next!=null&&!next.equals(dir)&&!MainActivity.report(next).exists(),"session joined the packed report");
            click(STOP);
            await(result(before,"USER_STOP"),10000,"stop after packing");
            require(hash.equals(MainActivity.digest(saved)),"original export damaged");
            ArchiveCases.run(c.getCacheDir());
            StorageCases.run(c.getCacheDir());
            android.util.Log.i("ClusterRender","AUDIT_REGRESSION_PASS default pending-cancel stale-stop spinner stale-confirm detach redaction");
            c.unregisterReceiver(receiver);
            out.putString("stream","\nRENDER_PASS API="+Build.VERSION.SDK_INT+" background="+background+" window="+window
                +" checks=ack,nodisplay,noack,render,stop,background,timeout,duplicate,removal,no-reacquire,repeat,"
                +"ambiguous,explicit,unavailable,destroy,pack,progress,export,retry,corruption,newreport,archive,storage"
                +" outcomes="+ReportZip.counts(outcomes)+" sha256="+hash+" bytes="+saved.length()
                +" path="+saved.getAbsolutePath()+"\n");
            finish(Activity.RESULT_OK,out);
        }catch(Throwable e){
            android.util.Log.e("ClusterRender","RENDER_FAIL "+State.current.message,e);
            out.putString("stream","\nRENDER_FAIL "+android.util.Log.getStackTraceString(e)+"\n");
            finish(Activity.RESULT_CANCELED,out);
        }
    }

    private static final String DOWNLOAD=MainActivity.DOWNLOAD,USB=MainActivity.USB,START=MainActivity.START,
        STOP=MainActivity.STOP,PACK=MainActivity.PACK;
}
