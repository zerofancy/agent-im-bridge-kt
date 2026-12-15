#!/usr/bin/env python3
"""Opt-in launchd integration: temporary root, fake app-server, no Feishu credentials or real models."""
import importlib.util
import json
import os
import re
import signal
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time

spec = importlib.util.spec_from_file_location('manager', Path(__file__).with_name('bridgectl.py'))
b = importlib.util.module_from_spec(spec); spec.loader.exec_module(b)
JAVA = r'''
package top.ntutn.agent.bridge;
import com.google.gson.*;
import com.sun.net.httpserver.*;
import java.nio.file.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
public class MainKt {
 public static void main(String[] args) throws Exception {
  Path root=Path.of(System.getenv("BRIDGE_ROOT")); String env=System.getenv("BRIDGE_ENV"), release=System.getenv("BRIDGE_RELEASE");
  Path dir=root.resolve("environments/"+env); Files.createDirectories(dir.resolve("control"));
  FatalErrorHandler.INSTANCE.install();
  RuntimeLifecycle life=new RuntimeLifecycle(new RuntimeEnvironment(root,env,release)); FatalErrorHandler.INSTANCE.attach(life);
  Process backend=new ProcessBuilder("/bin/sleep","3600").start();
  Files.writeString(dir.resolve("child.pid"),Long.toString(backend.pid()));
  Runtime.getRuntime().addShutdownHook(new Thread(()->{backend.destroyForcibly(); life.finish(life.getStopReason(),0,null);}));
  String token=UUID.randomUUID().toString(); AtomicBoolean draining=new AtomicBoolean("1".equals(System.getenv("BRIDGE_HOLD")));
  boolean reject=Files.exists(root.resolve("releases/"+release+"/reject"));
  HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),16);
  JsonObject endpoint=new JsonObject();endpoint.addProperty("port",server.getAddress().getPort());endpoint.addProperty("token",token);
  endpoint.addProperty("bootId",life.getBootId());endpoint.addProperty("pid",ProcessHandle.current().pid());endpoint.addProperty("startedAt",life.getStartedAt().toString());
  Files.writeString(dir.resolve("control/endpoint.json"),endpoint.toString());
  server.createContext("/",x->{try{
   if(!("Bearer "+token).equals(x.getRequestHeaders().getFirst("Authorization"))){x.sendResponseHeaders(403,-1);return;}
   String action=x.getRequestURI().getPath();
   if(action.equals("/crash")){
    // Fatal halt skips shutdown hooks; the probe must clean up its simulated child itself.
    backend.destroyForcibly();backend.waitFor();
    new Thread(()->{throw new IllegalStateException("secret-test");}).start();return;
   }
   if(action.equals("/drain"))draining.set(true);
   if(action.equals("/resume")||action.equals("/activate"))draining.set(false);
   if(action.startsWith("/reason/"))life.setStopReason(action.substring(8));
   JsonObject response=endpoint.deepCopy();response.remove("token");response.remove("port");
   response.addProperty("release",release);response.addProperty("connected",!reject);response.addProperty("closed",false);
   response.addProperty("draining",draining.get());response.addProperty("pending",Files.exists(dir.resolve("pending"))?1:0);
   byte[] data=response.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8); x.sendResponseHeaders(200,data.length);x.getResponseBody().write(data);
  }catch(Exception e){}finally{x.close();}});
  server.start();new CountDownLatch(1).await();
 }
}
'''


def wait(check, timeout=50):
    deadline=time.monotonic()+timeout
    while time.monotonic()<deadline:
        try:
            result=check()
            if result:return result
        except (OSError,RuntimeError,ValueError):pass
        time.sleep(.25)
    raise AssertionError('timed out waiting for integration checkpoint')


def main():
    if sys.platform!='darwin': raise RuntimeError('macOS only')
    repo=Path(__file__).resolve().parent.parent
    root=Path(tempfile.mkdtemp(prefix='bridge-launchd-test-'))
    m=b.Manager(root,'dev')
    prod=b.Manager(root,'prod')
    print('TEST_ROOT='+str(root),flush=True)
    try:
        dist=root/'distribution';shutil.copytree(repo/'build/install/agent-im-bridge-kt',dist)
        sources=root/'source';sources.mkdir();(sources/'MainKt.java').write_text(JAVA)
        classes=root/'classes';classes.mkdir()
        java_home=Path(subprocess.check_output(['/usr/libexec/java_home','-v','25'],text=True).strip())
        cp=':'.join(str(p) for p in (dist/'lib').glob('*.jar'))
        subprocess.run([str(java_home/'bin/javac'),'-cp',cp,'-d',str(classes),str(sources/'MainKt.java')],check=True)
        subprocess.run([str(java_home/'bin/jar'),'cf',str(dist/'lib/000-probe.jar'),'-C',str(classes),'.'],check=True)
        workspace=root/'workspace';workspace.mkdir()
        config=root/'fake-config.json';b.atomic(config,{'appId':'test-only','appSecret':'not-a-credential','allowedUserId':'test','tenant':'feishu'})
        m.init(workspace,config,str(java_home/'bin/java'))
        old=m.publish(dist);b.atomic(m.deploydir/'current',old.encode());m.start(old)
        first=m.wait_ready(old,stable=1);old_child=int((m.directory/'child.pid').read_text())
        print('PASS initial start pid='+str(first['pid']),flush=True)
        prodwork=root/'prod-workspace';prodwork.mkdir()
        prodconfig=root/'prod-config.json';b.atomic(prodconfig,{'appId':'different-test-bot','appSecret':'not-a-credential','allowedUserId':'test','tenant':'feishu'})
        prod.init(prodwork,prodconfig,str(java_home/'bin/java'))
        b.atomic(prod.deploydir/'current',old.encode());prod.start(old)
        ps=prod.wait_ready(old,stable=1)
        assert ps['pid']!=first['pid'] and prod.directory!=m.directory
        prod.stop();assert m.rpc()['bootId']==first['bootId']
        print('PASS prod/dev concurrent isolation and independent stop',flush=True)
        try:m.rpc('crash')
        except Exception:pass
        second=wait(lambda: (s if (s:=m.rpc())['bootId']!=first['bootId'] else None),60)
        wait(lambda:not b.alive(old_child))
        previous=b.read(m.directory/'lifecycle/previous.json')
        assert 'IllegalStateException' in previous['reason'] and previous['exitCode']==70
        print('PASS fatal restart pid='+str(second['pid']),flush=True)
        # Replacing build files must not change the already-running release.
        (dist/'version.txt').write_text('new')
        new=m.publish(dist);assert m.rpc()['release']==old
        (m.directory/'pending').touch()
        cancel=m.submit(new);wait(lambda:b.read(m.job_path(cancel))['state']=='draining')
        b.atomic(m.job_path(cancel).with_suffix('.cancel'),b'1')
        wait(lambda:b.read(m.job_path(cancel))['state']=='cancelled')
        assert not m.rpc()['draining'];(m.directory/'pending').unlink()
        print('PASS draining cancellation and old release unchanged',flush=True)
        # Kill only this temporary deployment executor. The application must survive and the job must resume.
        (m.directory/'pending').touch()
        resumed=m.submit(new);wait(lambda:b.read(m.job_path(resumed))['state']=='draining')
        label=m.label+'.deploy.'+resumed
        def executor_pid():
            text=b.run(['launchctl','print',m.domain+'/'+label],check=False).stdout
            match=re.search(r'(?m)^\s*pid = (\d+)',text)
            return int(match.group(1)) if match else None
        worker=wait(executor_pid);before=m.rpc()['bootId'];os.kill(worker,signal.SIGKILL)
        assert m.rpc()['bootId']==before
        wait(lambda:(pid if (pid:=executor_pid()) and pid!=worker else None),60)
        (m.directory/'pending').unlink()
        wait(lambda:b.read(m.job_path(resumed))['state']=='succeeded',70)
        assert m.rpc()['release']==new
        print('PASS executor SIGKILL recovery without killing Bridge',flush=True)
        job=m.submit(new);wait(lambda:b.read(m.job_path(job))['state']=='succeeded',70)
        assert m.rpc()['release']==new and not m.rpc()['draining']
        print('PASS independent deployment and activation',flush=True)
        # The loaded launchd arguments are still held: durable activation must also survive a later crash.
        before_restart = m.rpc()
        launcher_pid = int(b.run(['ps', '-o', 'ppid=', '-p', before_restart['pid']]).stdout)
        try:m.rpc('crash')
        except Exception:pass
        restarted = wait(lambda:(s if (s:=m.rpc())['bootId']!=before_restart['bootId'] else None),60)
        assert int(b.run(['ps', '-o', 'ppid=', '-p', restarted['pid']]).stdout) == launcher_pid
        assert not restarted['draining']
        print('PASS activated JVM restarts accepting work within same launcher pid='+str(launcher_pid),flush=True)
        (dist/'reject').write_text('candidate never ready');bad=m.publish(dist)
        job=m.submit(bad);wait(lambda:b.read(m.job_path(job))['state']=='rolled-back',170)
        assert m.rpc()['release']==new
        print('PASS failed candidate rollback',flush=True)
        wait(lambda: not list((Path.home()/'Library/LaunchAgents').glob(m.label+'.deploy.*.plist')), 15)
        assert not m.service.list_deploys(m.label)
        print('PASS terminal deploy plists cleaned up',flush=True)
        running=m.rpc();child=int((m.directory/'child.pid').read_text());m.stop()
        wait(lambda:not b.alive(child));time.sleep(2)
        assert not b.alive(running['pid'])
        assert b.run(['launchctl','print',m.domain+'/'+m.label],check=False).returncode!=0
        print('PASS manual stop stays stopped',flush=True)
        print('ALL LAUNCHD CHECKS PASSED',flush=True)
    finally:
        try:m.stop()
        except Exception:pass
        try:prod.stop()
        except Exception:pass
        for manager in (m,prod):
            for p in (Path.home()/'Library/LaunchAgents').glob(manager.label+'*.plist'):
                b.run(['launchctl','bootout',manager.domain+'/'+p.stem],check=False)
                b.run(['launchctl','enable',manager.domain+'/'+p.stem],check=False)
                p.unlink(missing_ok=True)
        # Preserve test logs/records for diagnosis; there are no credentials in this root.
        print('Evidence retained at '+str(root),flush=True)

if __name__=='__main__':main()
