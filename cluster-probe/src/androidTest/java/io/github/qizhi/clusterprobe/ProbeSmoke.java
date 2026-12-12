package io.github.qizhi.clusterprobe;
import android.app.*;
import android.content.*;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.io.*;
import static io.github.qizhi.clusterprobe.Session.Step;
import java.util.*;
import java.util.zip.*;

public class ProbeSmoke extends Instrumentation {
    @Override public void onCreate(Bundle args){super.onCreate(args);start();}
    interface Check{boolean ok()throws Exception;}
    static void require(boolean b,String message)throws Exception{if(!b)throw new Exception(message);}
    static void await(Check c,long ms,String description)throws Exception{
        long deadline=SystemClock.elapsedRealtime()+ms;
        do{if(c.ok())return;SystemClock.sleep(200);}while(SystemClock.elapsedRealtime()<deadline);
        throw new Exception("timeout: "+description+" "+Session.current.step+" "+Session.current.message);
    }
    static byte[] bytes(ZipFile z,String name)throws Exception{
        ZipEntry entry=z.getEntry(name);require(entry!=null,"missing "+name);try(InputStream in=z.getInputStream(entry);ByteArrayOutputStream out=new ByteArrayOutputStream()){MainActivity.copy(in,out,Long.MAX_VALUE);return out.toByteArray();}
    }
    static String text(ZipFile z,String name)throws Exception{return new String(bytes(z,name),MainActivity.UTF8);}
    static void verify(File f,boolean complete)throws Exception{
        require(f.isFile()&&f.length()>0,"missing ZIP");
        try(ZipFile z=new ZipFile(f)){
            String manifest=text(z,"SHA256-MANIFEST.txt");
            int count=0;
            for(String line:manifest.split("\n")){
                if(line.startsWith("SHA256")||line.isEmpty())continue;
                String[] p=line.split("  ",3);require(p.length==3,"manifest format");
                ZipEntry entry=z.getEntry(p[2]);require(entry!=null,"missing "+p[2]);require(entry.getSize()==Long.parseLong(p[1]),"size "+p[2]);
                try(InputStream in=z.getInputStream(entry)){require(MainActivity.digestStream(in).equals(p[0]),"digest "+p[2]);}count++;
            }
            require(count==z.size()-1,"manifest coverage mismatch");
            if(complete){
                require(text(z,"hardware.txt").contains("SDK="+Build.VERSION.SDK_INT),"wrong SDK");
                require(text(z,"coverage.txt").contains("static-success=true"),"static scan failed");
                require(z.getEntry("packages_inventory.txt")!=null,"missing inventory");
                String timeline=text(z,"timeline.txt");for(int n=0;n<4;n++)require(timeline.contains("marker "+MainActivity.STAGES[n]),"missing captured stage "+n);
                String coverage=text(z,"coverage.txt");
                for(String stage:MainActivity.STAGES){
                    require(coverage.contains("stage="+stage+" snapshots=1 reason=ok"),"stage not captured "+stage);
                    require(timeline.contains("marker-request "+stage+" elapsed=")&&timeline.contains("marker-result "+stage+" snapshot="),"missing timestamps");
                }
                require(text(z,"root-status.txt").contains("not requested"),"unexpected root");
                require(z.getEntry("capture-complete.txt")!=null,"missing completed marker");
            }else require(z.getEntry("RECOVERED_PARTIAL.txt")!=null,"partial report mislabeled");
        }
    }
    static Button button(View v,String label){
        if(v instanceof Button&&label.contentEquals(((Button)v).getText()))return (Button)v;
        if(v instanceof ViewGroup){ViewGroup g=(ViewGroup)v;for(int n=0;n<g.getChildCount();n++){Button b=button(g.getChildAt(n),label);if(b!=null)return b;}}
        return null;
    }
    static final String DOWNLOAD="保存到 Download 文件夹",USB="保存到 U 盘",START="开始完整采集",
            STOP="结束采集并整理报告",REBUILD="重新整理最近报告";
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
    void step(Step step,int seconds)throws Exception{
        await(()->Session.current.step==step||Session.current.step==Step.ERROR,seconds*1000L,step.toString());
        require(Session.current.step==step,"expected "+step+" got "+Session.current.step+" "+Session.current.message);
    }
    void monitor(boolean saving)throws Exception{
        long end=SystemClock.elapsedRealtime()+300000;
        int last=-1,changes=0;
        boolean io=false,verify=false;
        while(SystemClock.elapsedRealtime()<end){
            Session s=Session.current;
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
        require(Session.current.step==(saving?Step.SUCCESS:Step.READY)&&Session.current.percent==100,"unfinished "+Session.current.message);
        android.util.Log.i("ClusterProbe","PROGRESS_PASS save="+saving+" changes="+changes);
    }
    static void fixture(File dir,int mib)throws Exception{
        try(FileOutputStream out=new FileOutputStream(new File(dir,"test-large-payload.bin"))){
            Random rng=new Random(42);byte[] chunk=new byte[65536];
            for(int i=0;i<mib*16;i++){rng.nextBytes(chunk);out.write(chunk);}
        }
        for(int i=0;i<300;i++)MainActivity.writeFile(new File(dir,"many/part-"+i+".txt"),"test "+i+"\n");
    }
    static File publicExport(File src)throws Exception{
        File dst=new File(Session.current.destination.split("\n",2)[0]);
        require(dst.getParentFile().getCanonicalFile().equals(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).getCanonicalFile()),"not public Download");
        String hash=MainActivity.digest(dst);
        require(dst.length()==src.length()&&hash.equals(MainActivity.digest(src)),"export digest");
        require(Session.current.destination.contains(hash),"missing displayed digest");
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
    @Override public void onStart(){
        Bundle out=new Bundle();
        try{
            Context c=getTargetContext();
            Intent launch=new Intent(c,MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            MainActivity first=(MainActivity)startActivitySync(launch);waitForIdleSync();
            require(!enabled(DOWNLOAD)&&!enabled(STOP),"enabled before capture");
            captureUi("home");
            runOnMainSync(()->{first.startProbe(false,false);first.startProbe(true,true);});
            step(Step.COLLECTING,180);
            require(!enabled(DOWNLOAD)&&!enabled(START),"enabled during capture");
            runOnMainSync(first::recreate);
            await(()->resumed!=null&&resumed!=first&&enabled(STOP),15000,"recreate");
            require(!enabled(DOWNLOAD)&&!enabled(START),"recreated UI lost active state");
            runOnMainSync(()->resumed.moveTaskToBack(true));
            for(int n=0;n<4;n++){
                c.startService(new Intent(c,MainActivity.Probe.class).setAction("mark").putExtra("marker",MainActivity.STAGES[n]));
                SystemClock.sleep(2500);
            }
            MainActivity a=(MainActivity)startActivitySync(new Intent(c,MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TASK));
            waitForIdleSync();
            click(STOP);
            require(!enabled(STOP)&&!enabled(DOWNLOAD)&&!enabled(START),"buttons active while stopping");
            step(Step.READY,240);
            File dir=MainActivity.latestSession(c.getFilesDir());
            require(dir!=null&&Session.current.percent==100,"missing report or progress");
            File report=MainActivity.report(dir);verify(report,true);
            fixture(dir,Build.VERSION.SDK_INT==25?112:32);
            click(REBUILD);
            require(!enabled(DOWNLOAD)&&!enabled(START)&&!enabled(REBUILD),"buttons active during packing");
            captureUi("packing");
            monitor(false); verify(report,true);
            click(USB);
            step(Step.ERROR,180);
            require(Session.current.percent!=100&&Session.current.canSave()&&Session.current.destination.isEmpty(),"USB false positive");
            click(DOWNLOAD);
            require(!enabled(START)&&!enabled(STOP)&&!enabled(DOWNLOAD)&&!enabled(USB),"buttons active during save");
            monitor(true);
            File downloads=publicExport(report);
            await(()->enabled(DOWNLOAD),5000,"saved report controls");
            captureUi("saved");
            require(downloads.getName().equals(report.getName()),"unexpected file name");
            verify(downloads,true);
            String hash=MainActivity.digest(downloads);
            click(DOWNLOAD);
            step(Step.SUCCESS,300);
            File second=publicExport(report);
            require(!second.equals(downloads)&&hash.equals(MainActivity.digest(downloads)),"previous export changed");
            try(RandomAccessFile broken=new RandomAccessFile(report,"rw")){broken.setLength(report.length()-22);}
            click(DOWNLOAD);
            step(Step.ERROR,60);
            require(!Session.current.canSave()&&Session.current.percent!=100,"accepted corrupt source");
            click(REBUILD);step(Step.READY,300);verify(report,true);
            require(!MainActivity.Probe.rootGranted("exit=1\nuid=0")&&!MainActivity.Probe.rootGranted("ERROR missing su")&&
                !MainActivity.Probe.rootGranted("exit=0\nuid=10000")&&MainActivity.Probe.rootGranted("exit=0\ntruncated=false\nuid=0(root)"),"Root status parsing");
            runOnMainSync(()->a.startProbe(true,true));
            step(Step.COLLECTING,240);
            File partial=MainActivity.latestSession(c.getFilesDir());
            require(partial!=null&&!partial.equals(dir)&&!enabled(DOWNLOAD),"stale session");
            require(new File(partial,"static-complete.txt").isFile(),"second static failed");
            File testApk=new File(partial,"apks/"+getContext().getPackageName()+"/0.apk");
            require(testApk.isFile()&&testApk.length()>0,"test package APK was not copied");
            runOnMainSync(()->a.mark(0,"设备不支持"));
            SystemClock.sleep(500);
            c.stopService(new Intent(c,MainActivity.Probe.class));
            step(Step.ERROR,60);
            require(!Session.current.canSave()&&!MainActivity.report(partial).exists(),"interruption published as complete");
            click(REBUILD);step(Step.READY,180);
            File recovered=MainActivity.report(partial);verify(recovered,false);
            try(ZipFile zip=new ZipFile(recovered)){
                require(text(zip,"coverage.txt").contains("status=PARTIAL")&&text(zip,"timeline.txt").contains("unavailable "+MainActivity.STAGES[0]),"wrong partial state");
                String root=text(zip,"root-status.txt");
                require(root.contains("requested=true")&&root.contains("granted="),"missing Root result");
                android.util.Log.i("ClusterProbe","ROOT_APK_PASS "+root.replace('\n',' '));
            }
            ArchiveCases.run(c.getCacheDir());
            StorageCases.run(c.getCacheDir());
            require(hash.equals(MainActivity.digest(downloads)),"original export damaged");
            out.putString("stream","\nSMOKE_PASS API="+Build.VERSION.SDK_INT+
                " checks=background,recreate,4markers,large,many,progress,export,retry,recovery,root,apks,corruption,storage"+
                " sha256="+hash+" bytes="+downloads.length()+" path="+downloads.getAbsolutePath()+"\n");
            finish(Activity.RESULT_OK,out);
        }catch(Throwable e){
            android.util.Log.e("ClusterProbe","SMOKE_FAIL "+Session.current.message,e);
            out.putString("stream","\nSMOKE_FAIL "+android.util.Log.getStackTraceString(e)+"\n");finish(Activity.RESULT_CANCELED,out);
        }
    }
}
