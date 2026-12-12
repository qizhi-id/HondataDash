package io.github.qizhi.clusterprobe;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import android.os.SystemClock;

/** Read only the earlier diagnostic app's own report files, after explicit existing-su consent. */
final class LegacyRecovery {
    private static final String BASE="/data/data/io.github.qizhi.clusterprobe/files";
    private static final long MAX=192L*1024*1024;
    private long remaining=MAX, copied=0;
    static File recover(File parent)throws Exception{return new LegacyRecovery().run(parent);}
    private File run(File parent)throws Exception{
        String identity=readText("id",4096);
        if(!identity.contains("uid=0"))throw new IOException("Existing Root not granted");
        String name=readText("cat '"+BASE+"/latest-session.txt'",4096).trim();
        if(!name.matches("session-[0-9]{10,17}"))throw new IOException("R03 session pointer missing or invalid");
        String source=BASE+"/"+name;
        File staging=new File(parent,"recovery-"+System.currentTimeMillis());
        if(!staging.mkdir())throw new IOException("Cannot create recovery directory");
        try{
            if(parent.getUsableSpace()<32L*1024*1024)throw new IOException("Insufficient internal storage");
            // Only known report folders and file types, never app settings/databases or other packages.
            walk(source,staging,"",0);
            if(!new File(staging,"hardware.txt").isFile()&&!new File(staging,"timeline.txt").isFile())throw new IOException("No recognizable R03 diagnostics");
            MainActivity.writeFile(new File(staging,"recovery-source.txt"),"Read-only import from R03 "+name+"\n");
            File result=new File(parent,"session-"+System.currentTimeMillis());
            if(!staging.renameTo(result))throw new IOException("Recovery directory rename failed");
            return result;
        }catch(Exception e){erase(staging);throw e;}
    }
    private void walk(String src,File dest,String rel,int depth)throws Exception{
        if(depth>3)throw new IOException("Unexpected report directory depth");
        String listing=readText("ls -1 '"+src+"'",512*1024);
        for(String name:listing.split("\n")){
            name=name.trim();if(!name.matches("[A-Za-z0-9_.-]+")||name.equals(".")||name.equals(".."))continue;
            String next=rel.isEmpty()?name:rel+"/"+name;
            String remote=src+"/"+name;File local=new File(dest,name);
            boolean sub=next.equals("snapshots")||next.equals("packages")||next.equals("apks")||next.matches("apks/[A-Za-z0-9_.-]+");
            if(sub){
                if(!local.mkdir()&&!local.isDirectory())throw new IOException("mkdir failed "+next);
                walk(remote,local,next,depth+1);
            }else if(allowed(next)){
                long space=dest.getUsableSpace();
                long cap=Math.min(remaining,Math.max(0,(space-24L*1024*1024)/2));
                if(cap<=0)throw new IOException("Recovery storage budget exhausted");
                MainActivity.progress("恢复 "+next+"  已复制 "+MainActivity.amount(copied),-1);
                try(FileOutputStream out=new FileOutputStream(local)){
                    long size=runCommand("if [ -f '"+remote+"' ] && [ ! -L '"+remote+"' ]; then cat '"+remote+"'; else exit 1; fi",out,cap,90000);
                    out.getFD().sync();remaining-=size;copied+=size;
                }
            }
        }
    }
    private static boolean allowed(String p){
        return p.matches("[A-Za-z0-9_.-]+[.]txt")||p.matches("(snapshots|packages)/[A-Za-z0-9_.-]+[.]txt")||p.matches("apks/[A-Za-z0-9_.-]+/[0-9]+[.]apk");
    }
    private static String readText(String cmd,long max)throws Exception{
        ByteArrayOutputStream out=new ByteArrayOutputStream();runCommand(cmd,out,max,15000);return new String(out.toByteArray(),MainActivity.UTF8);
    }
    private static long runCommand(String cmd,OutputStream out,long cap,long timeout)throws Exception{
        java.lang.Process p=new ProcessBuilder("su","-c",cmd+" 2>/dev/null").start();
        FutureTask<Long> work=new FutureTask<>(()->{try(InputStream in=p.getInputStream()){return MainActivity.copy(in,out,cap);}});
        Thread thread=new Thread(work);thread.setDaemon(true);thread.start();
        try{
            long size=work.get(timeout,TimeUnit.MILLISECONDS);
            long deadline=SystemClock.elapsedRealtime()+3000;
            while(SystemClock.elapsedRealtime()<deadline){
                try{if(p.exitValue()!=0)throw new IOException("Root read failed");return size;}catch(IllegalThreadStateException e){Thread.sleep(50);}
            }
            throw new IOException("Root read timed out");
        }finally{work.cancel(true);p.destroy();}
    }
    private static void erase(File f){
        if(f.isDirectory()){File[] files=f.listFiles();if(files!=null)for(File child:files)erase(child);}
        f.delete();
    }
}
