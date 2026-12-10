package io.github.fangtianq.callsms.xposed;

import android.app.Application;
import android.content.Context;
import android.content.pm.ProviderInfo;
import android.util.Log;

import java.lang.reflect.Method;

import io.github.fangtianq.callsms.core.Target;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * 模块入口（API 101/102）。
 *
 * scope 只有两个 provider 包：com.android.providers.telephony / com.android.providers.contacts。
 * 不碰 system_server、不碰 SystemUI —— 这两个进程只要 Hook 出问题就会牵连整机。
 *
 * 1.1.5 及以前「LSPosed 明明激活了却无应答」有两个坑：
 *
 * ① 进程名判断错了（issue #2）：AOSP 里这两个 provider 跟包名并不同名进程，
 *    telephony provider 跑在 com.android.phone（sharedUserId android.uid.phone），
 *    contacts provider 跑在 android.process.acore。老代码一句 pkg.equals(processName)
 *    直接把两个 provider 进程全 skip 了 —— 所以 1.1.5 实际上在任何机器上都没生效过。
 *
 * ② 注册时机错了（issue #1）：ActivityThread.handleBindApplication 的顺序是
 *    创建 Application → installContentProviders（装 provider，内部调 attachInfo）→ callApplicationOnCreate
 *    模块回调在 provider 装好之后才到，只 Hook ContentProvider.attachInfo 对「纯 provider 进程」
 *    永远等不到回调；而兜底用 ActivityThread.getSystemContext() 注册出来的接收器包名是 "android"，
 *    App 用 setPackage(provider 包) 发广播时被 AMS 按包名过滤掉。
 *
 * 现在的方案（都是幂等的，谁先成功谁生效）：
 *   ① onPackageReady 里用 ActivityThread.currentApplication() 取 Application Context，
 *      若它的包名不是 scope 包（宿主进程的 Application），再 createPackageContext 拿 provider 包自己的 Context
 *   ② Hook ContentProvider.attachInfo —— 兜住「进程已在跑、之后才 new 出 provider」的情况
 *   ③ Hook Instrumentation.callApplicationOnCreate —— 万一 ① 拿不到 Context 时的第二重兜底
 */
public final class ModuleEntry extends XposedModule {

    private static final String TAG = "FTQCallSms";

    private volatile String processName = "";
    /** onPackageReady 告知的 scope 包 —— 本进程真正承载的 provider 包，最权威 */
    private volatile String scopePkg = "";
    private volatile boolean hooksInstalled;
    private volatile boolean appHookInstalled;
    private volatile boolean attachHookInstalled;

    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        processName = param.getProcessName();
        log(Log.INFO, TAG, "module_loaded process=" + processName
                + " api=" + getApiVersion()
                + " framework=" + getFrameworkName() + "@" + getFrameworkVersion());
    }

    /**
     * Application 创建完成后回调。
     *
     * 这里一定能拿到 provider 进程自己的 Application Context（currentApplication），
     * 所以在这一步注册接收器是保底必成的；顺带把两个 Hook 挂上，
     * 用来兜住「进程已经在跑、之后才 new 出 provider」的情况。
     */
    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        String pkg = param.getPackageName();
        // 注意：这里不能按进程名过滤。scope 里的两个 provider 在 AOSP 上分别跑在
        // com.android.phone / android.process.acore 里，进程名和包名压根不一样（issue #2）。
        if (!Target.isScopePackage(pkg)) {
            return;
        }
        scopePkg = pkg;
        log(Log.INFO, TAG, "package_ready pkg=" + pkg + " process=" + processName);
        installHooks(param.getClassLoader(), pkg);
        tryCurrentApplication();
    }

    private synchronized void installHooks(ClassLoader cl, String pkg) {
        if (cl == null || hooksInstalled) {
            return;
        }
        hooksInstalled = true;

        if (!appHookInstalled) {
            try {
                Class<?> instr = cl.loadClass("android.app.Instrumentation");
                Method m = instr.getDeclaredMethod("callApplicationOnCreate", Application.class);
                m.setAccessible(true);
                hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
                        .intercept(chain -> {
                            Object appArg = argOf(chain);
                            Object ret = chain.proceed();
                            installFrom(appArg, "application_on_create");
                            return ret;
                        });
                appHookInstalled = true;
                log(Log.INFO, TAG, "hook_registered Instrumentation.callApplicationOnCreate pkg=" + pkg);
            } catch (Throwable t) {
                log(Log.ERROR, TAG, "hook_callApplicationOnCreate_failed pkg=" + pkg, t);
            }
        }

        if (!attachHookInstalled) {
            try {
                Class<?> cp = cl.loadClass("android.content.ContentProvider");
                Method attach = cp.getDeclaredMethod("attachInfo", Context.class, ProviderInfo.class);
                attach.setAccessible(true);
                // 不用 setId：API 101 的 HookBuilder 没有该方法
                hook(attach)
                        .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
                        .intercept(chain -> {
                            // Chain 在 proceed() 之后状态不可依赖，参数必须在调用前取
                            Object ctxArg = argOf(chain);
                            try {
                                return chain.proceed();
                            } finally {
                                installFrom(ctxArg, "attach_info");
                            }
                        });
                attachHookInstalled = true;
                log(Log.INFO, TAG, "hook_registered ContentProvider.attachInfo pkg=" + pkg);
            } catch (Throwable t) {
                log(Log.ERROR, TAG, "hook_attachInfo_failed pkg=" + pkg, t);
            }
        }
    }

    private void tryCurrentApplication() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Method current = at.getDeclaredMethod("currentApplication");
            current.setAccessible(true);
            Object app = current.invoke(null);
            if (app != null) {
                installFrom(app, "package_ready");
            } else {
                log(Log.WARN, TAG, "current_application_null");
            }
        } catch (Throwable t) {
            log(Log.WARN, TAG, "current_application_unavailable: " + t);
        }
    }

    /**
     * 从 Application / ContentProvider 对象里取 Context 交给桥接器。
     *
     * 关键（issue #1 二次，1.1.13 实测暴露）：
     * AMS 给「动态注册的接收器」做 setPackage 过滤时，比的是接收器所在进程的**本尊包名**，
     * 而不是注册时 context.getPackageName() 伪造出来的包名。短信 provider 跑在 com.android.phone
     * 进程（sharedUserId android.uid.phone），本尊包是 com.android.phone。若用
     * createPackageContext("com.android.providers.telephony") 注册，filter 记的仍是 com.android.phone，
     * App 用 setPackage("...telephony") 发广播就永远投递不到 → 「短信 provider：NO」。
     * 此前 1.1.6 里那条 `bridge_ready pkg=com.android.providers.contacts` 也是同一类错误的另一种表现。
     *
     * 所以现在：只用「进程本尊包」的 Context 注册 —— currentApplication() / attachInfo 给的本来就是它。
     * 判定不出目标进程时宁可不注册，也绝不 createPackageContext 去猜。
     */
    private void installFrom(Object owner, String via) {
        try {
            if (!(owner instanceof Context)) {
                return;
            }
            Context base = ((Context) owner).getApplicationContext();
            if (base == null) {
                base = (Context) owner;
            }

            Target mine = targetForThisProcess();
            if (mine == null) {
                if (!ProviderBridge.isInstalled()) {
                    log(Log.WARN, TAG, "install_skipped reason=unknown_process base_pkg="
                            + base.getPackageName() + " process=" + processName
                            + " scope=" + scopePkg + " via=" + via);
                }
                return;
            }

            String basePkg = base.getPackageName();
            // 本尊包 Context（currentApplication / attachInfo 正常都给这个），直接用
            if (mine.bridgePackage.equals(basePkg)) {
                ProviderBridge.install(this, base, via);
                return;
            }
            // 极少数 ROM 下 currentApplication 给的是别的包（如宿主壳），按本尊包建一次 Context 兜底
            if (!ProviderBridge.isInstalled()) {
                try {
                    Context c = base.createPackageContext(mine.bridgePackage,
                            Context.CONTEXT_IGNORE_SECURITY);
                    ProviderBridge.install(this, c, via + "+pkg_ctx");
                } catch (Throwable t) {
                    log(Log.WARN, TAG, "install_pkg_ctx_failed want=" + mine.bridgePackage
                            + " base_pkg=" + basePkg + " via=" + via + " err=" + t);
                }
            }
            if (!ProviderBridge.isInstalled()) {
                log(Log.WARN, TAG, "install_skipped reason=ctx_package_mismatch want="
                        + mine.bridgePackage + " base_pkg=" + basePkg
                        + " process=" + processName + " via=" + via);
            }
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "install_from_" + via + "_failed", t);
        }
    }

    /** 本进程唯一承载的 provider：优先进程名映射（最准），其次 scope 包；判不出返回 null */
    private Target targetForThisProcess() {
        Target byProcess = Target.ofProcess(processName);
        if (byProcess != null) {
            return byProcess;
        }
        if (Target.isScopePackage(scopePkg)) {
            for (Target t : Target.values()) {
                if (t.providerPackage.equals(scopePkg)) {
                    return t;
                }
            }
        }
        return null;
    }

    private static Object argOf(XposedInterface.Chain chain) {
        try {
            return chain.getArg(0);
        } catch (Throwable t) {
            return null;
        }
    }
}
