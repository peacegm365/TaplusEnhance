#!/usr/bin/env python3
"""Load the module client first, with the untouched native factory as fallback."""
import pathlib
import re
import sys

HEADER = '.method public static whitelist createInterceptor(Landroid/app/Activity;)Lmiui/contentcatcher/IInterceptor;'
NATIVE_HEADER = HEADER.replace('public static whitelist createInterceptor', 'private static taplusCreateNative')
CLIENT_FIELD = '.field private static volatile taplusClient:Ljava/lang/reflect/Constructor;'
WRAPPER = '''
.method public static whitelist createInterceptor(Landroid/app/Activity;)Lmiui/contentcatcher/IInterceptor;
    .locals 5
    :try_start_taplus
    sget-object v0, Lmiui/contentcatcher/InterceptorFactory;->taplusClient:Ljava/lang/reflect/Constructor;
    if-nez v0, :taplus_construct
    new-instance v0, Ldalvik/system/PathClassLoader;
    const-string v1, "/dev/taplus/client.jar"
    const-class v2, Lmiui/contentcatcher/InterceptorFactory;
    invoke-virtual {v2}, Ljava/lang/Class;->getClassLoader()Ljava/lang/ClassLoader;
    move-result-object v2
    invoke-direct {v0, v1, v2}, Ldalvik/system/PathClassLoader;-><init>(Ljava/lang/String;Ljava/lang/ClassLoader;)V
    const-string v1, "com.miui.contentcatcher.Interceptor"
    invoke-virtual {v0, v1}, Ljava/lang/ClassLoader;->loadClass(Ljava/lang/String;)Ljava/lang/Class;
    move-result-object v1
    invoke-virtual {v1}, Ljava/lang/Class;->getClassLoader()Ljava/lang/ClassLoader;
    move-result-object v2
    if-ne v2, v0, :taplus_fallback
    const-class v2, Landroid/app/Activity;
    filled-new-array {v2}, [Ljava/lang/Class;
    move-result-object v2
    invoke-virtual {v1, v2}, Ljava/lang/Class;->getConstructor([Ljava/lang/Class;)Ljava/lang/reflect/Constructor;
    move-result-object v0
    sput-object v0, Lmiui/contentcatcher/InterceptorFactory;->taplusClient:Ljava/lang/reflect/Constructor;
    :taplus_construct
    filled-new-array {p0}, [Ljava/lang/Object;
    move-result-object v1
    invoke-virtual {v0, v1}, Ljava/lang/reflect/Constructor;->newInstance([Ljava/lang/Object;)Ljava/lang/Object;
    move-result-object v0
    check-cast v0, Lmiui/contentcatcher/IInterceptor;
    return-object v0
    :try_end_taplus
    .catch Ljava/lang/Exception; {:try_start_taplus .. :try_end_taplus} :taplus_error
    .catch Ljava/lang/LinkageError; {:try_start_taplus .. :try_end_taplus} :taplus_error
    :taplus_error
    move-exception v0
    const-string v1, "TaplusInjector"
    const-string v2, "Module client unavailable; using system AES"
    invoke-static {v1, v2, v0}, Landroid/util/Log;->w(Ljava/lang/String;Ljava/lang/String;Ljava/lang/Throwable;)I
    :taplus_fallback
    invoke-static {p0}, Lmiui/contentcatcher/InterceptorFactory;->taplusCreateNative(Landroid/app/Activity;)Lmiui/contentcatcher/IInterceptor;
    move-result-object v0
    return-object v0
.end method
'''


BLOCKED = "Lmiui/contentcatcher/InterceptorFactory;->taplusBlocked(Landroid/app/Activity;)Z"
LEGACY_WRAPPER = WRAPPER.replace('    :try_start_taplus', f'''    invoke-static {{p0}}, {BLOCKED}
    move-result v0
    if-nez v0, :taplus_fallback
    :try_start_taplus''')


# The receiver runs on the proxy's AES handler. The same registration also acts as a
# Supplier so the client can recheck its lifetime after switching to the UI thread.
BALL_RECEIVER = '''.class final Lmiui/contentcatcher/TaplusBallReceiver;
.super Landroid/content/BroadcastReceiver;
.implements Ljava/util/function/Supplier;

.field private final proxy:Lmiui/contentcatcher/InterceptorProxy;

.method constructor <init>(Lmiui/contentcatcher/InterceptorProxy;)V
    .locals 0
    invoke-direct {p0}, Landroid/content/BroadcastReceiver;-><init>()V
    iput-object p1, p0, Lmiui/contentcatcher/TaplusBallReceiver;->proxy:Lmiui/contentcatcher/InterceptorProxy;
    return-void
.end method

.method public get()Ljava/lang/Object;
    .locals 2
    iget-object v0, p0, Lmiui/contentcatcher/TaplusBallReceiver;->proxy:Lmiui/contentcatcher/InterceptorProxy;
    const/4 v1, 0x0
    invoke-virtual {v0, p0, v1}, Lmiui/contentcatcher/InterceptorProxy;->taplusBallClient(Lmiui/contentcatcher/TaplusBallReceiver;Landroid/content/Intent;)Lmiui/contentcatcher/IInterceptor;
    move-result-object v0
    return-object v0
.end method

.method public onReceive(Landroid/content/Context;Landroid/content/Intent;)V
    .locals 3
    :try_start_ball
    iget-object v0, p0, Lmiui/contentcatcher/TaplusBallReceiver;->proxy:Lmiui/contentcatcher/InterceptorProxy;
    invoke-virtual {v0, p0, p2}, Lmiui/contentcatcher/InterceptorProxy;->taplusBallClient(Lmiui/contentcatcher/TaplusBallReceiver;Landroid/content/Intent;)Lmiui/contentcatcher/IInterceptor;
    move-result-object v0
    if-eqz v0, :done
    invoke-virtual {v0}, Ljava/lang/Object;->getClass()Ljava/lang/Class;
    move-result-object v0
    invoke-virtual {v0}, Ljava/lang/Class;->getClassLoader()Ljava/lang/ClassLoader;
    move-result-object v0
    const-string v1, "com.taplus.inject.BallTouch"
    invoke-virtual {v0, v1}, Ljava/lang/ClassLoader;->loadClass(Ljava/lang/String;)Ljava/lang/Class;
    move-result-object v0
    invoke-virtual {v0}, Ljava/lang/Class;->newInstance()Ljava/lang/Object;
    move-result-object v0
    check-cast v0, Ljava/util/function/BiConsumer;
    invoke-interface {v0, p0, p2}, Ljava/util/function/BiConsumer;->accept(Ljava/lang/Object;Ljava/lang/Object;)V
    :try_end_ball
    .catch Ljava/lang/Throwable; {:try_start_ball .. :try_end_ball} :failed
    :done
    return-void
    :failed
    move-exception v0
    const-string v1, "TaplusPickedMedia"
    const-string v2, "ball AES dispatch failed"
    invoke-static {v1, v2, v0}, Landroid/util/Log;->w(Ljava/lang/String;Ljava/lang/String;Ljava/lang/Throwable;)I
    return-void
.end method

.method static matches(Landroid/app/Activity;Landroid/content/Intent;)Z
    .locals 5
    const-string v0, "com.taplus.enhance.BALL_TOUCH"
    invoke-virtual {p1}, Landroid/content/Intent;->getAction()Ljava/lang/String;
    move-result-object v1
    invoke-virtual {v0, v1}, Ljava/lang/String;->equals(Ljava/lang/Object;)Z
    move-result v0
    if-eqz v0, :reject
    invoke-virtual {p0}, Landroid/app/Activity;->getPackageName()Ljava/lang/String;
    move-result-object v0
    invoke-virtual {p1}, Landroid/content/Intent;->getPackage()Ljava/lang/String;
    move-result-object v1
    invoke-virtual {v0, v1}, Ljava/lang/String;->equals(Ljava/lang/Object;)Z
    move-result v0
    if-eqz v0, :reject
    const-string v0, "at"
    const-wide/16 v1, 0x0
    invoke-virtual {p1, v0, v1, v2}, Landroid/content/Intent;->getLongExtra(Ljava/lang/String;J)J
    move-result-wide v1
    invoke-static {}, Landroid/os/SystemClock;->uptimeMillis()J
    move-result-wide v3
    sub-long/2addr v3, v1
    const-wide/16 v1, 0x0
    cmp-long v0, v3, v1
    if-ltz v0, :reject
    const-wide/16 v1, 0x5dc
    cmp-long v0, v3, v1
    if-gtz v0, :reject
    invoke-virtual {p0}, Landroid/app/Activity;->isFinishing()Z
    move-result v0
    if-nez v0, :reject
    invoke-virtual {p0}, Landroid/app/Activity;->isDestroyed()Z
    move-result v0
    if-nez v0, :reject
    invoke-virtual {p0}, Landroid/app/Activity;->getWindow()Landroid/view/Window;
    move-result-object v0
    if-eqz v0, :reject
    invoke-virtual {v0}, Landroid/view/Window;->getAttributes()Landroid/view/WindowManager$LayoutParams;
    move-result-object v0
    iget v0, v0, Landroid/view/WindowManager$LayoutParams;->flags:I
    and-int/lit16 v0, v0, 0x2000
    if-nez v0, :reject
    const-string v0, "activity"
    invoke-virtual {p1, v0}, Landroid/content/Intent;->getStringExtra(Ljava/lang/String;)Ljava/lang/String;
    move-result-object v0
    if-eqz v0, :reject
    invoke-virtual {p0}, Landroid/app/Activity;->getComponentName()Landroid/content/ComponentName;
    move-result-object v1
    invoke-virtual {v1}, Landroid/content/ComponentName;->getClassName()Ljava/lang/String;
    move-result-object v1
    invoke-virtual {v0, v1}, Ljava/lang/String;->equals(Ljava/lang/Object;)Z
    move-result v2
    if-nez v2, :accept
    const-string v2, "-"
    invoke-virtual {v1, v2}, Ljava/lang/String;->concat(Ljava/lang/String;)Ljava/lang/String;
    move-result-object v3
    invoke-virtual {v0, v3}, Ljava/lang/String;->startsWith(Ljava/lang/String;)Z
    move-result v3
    if-nez v3, :accept
    invoke-virtual {v0, v2}, Ljava/lang/String;->concat(Ljava/lang/String;)Ljava/lang/String;
    move-result-object v3
    invoke-virtual {v1, v3}, Ljava/lang/String;->startsWith(Ljava/lang/String;)Z
    move-result v3
    return v3
    :accept
    const/4 v0, 0x1
    return v0
    :reject
    const/4 v0, 0x0
    return v0
.end method
'''


BALL_FIELD = '.field private volatile taplusBall:Lmiui/contentcatcher/TaplusBallReceiver;'
BALL_PROXY = '''
.method private taplusBallResume()V
    .locals 6
    :try_start_ball
    iget-object v1, p0, Lmiui/contentcatcher/InterceptorProxy;->taplusBall:Lmiui/contentcatcher/TaplusBallReceiver;
    if-nez v1, :done
    iget-object v4, p0, Lmiui/contentcatcher/InterceptorProxy;->mHandler:Landroid/os/Handler;
    instance-of v1, v4, Lmiui/contentcatcher/InterceptorHandler;
    if-eqz v1, :done
    iget-object v0, p0, Lmiui/contentcatcher/InterceptorProxy;->mActivityRef:Ljava/lang/ref/WeakReference;
    invoke-virtual {v0}, Ljava/lang/ref/WeakReference;->get()Ljava/lang/Object;
    move-result-object v0
    check-cast v0, Landroid/app/Activity;
    if-eqz v0, :done
    new-instance v1, Lmiui/contentcatcher/TaplusBallReceiver;
    invoke-direct {v1, p0}, Lmiui/contentcatcher/TaplusBallReceiver;-><init>(Lmiui/contentcatcher/InterceptorProxy;)V
    new-instance v2, Landroid/content/IntentFilter;
    const-string v3, "com.taplus.enhance.BALL_TOUCH"
    invoke-direct {v2, v3}, Landroid/content/IntentFilter;-><init>(Ljava/lang/String;)V
    const-string v3, "com.miui.contentextension.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
    const/4 v5, 0x2
    iput-object v1, p0, Lmiui/contentcatcher/InterceptorProxy;->taplusBall:Lmiui/contentcatcher/TaplusBallReceiver;
    invoke-virtual/range {v0 .. v5}, Landroid/content/Context;->registerReceiver(Landroid/content/BroadcastReceiver;Landroid/content/IntentFilter;Ljava/lang/String;Landroid/os/Handler;I)Landroid/content/Intent;
    :try_end_ball
    .catch Ljava/lang/Exception; {:try_start_ball .. :try_end_ball} :failed
    :done
    return-void
    :failed
    move-exception v0
    const/4 v1, 0x0
    iput-object v1, p0, Lmiui/contentcatcher/InterceptorProxy;->taplusBall:Lmiui/contentcatcher/TaplusBallReceiver;
    const-string v1, "TaplusPickedMedia"
    const-string v2, "ball receiver registration failed"
    invoke-static {v1, v2, v0}, Landroid/util/Log;->w(Ljava/lang/String;Ljava/lang/String;Ljava/lang/Throwable;)I
    return-void
.end method

.method private taplusBallPause()V
    .locals 2
    iget-object v1, p0, Lmiui/contentcatcher/InterceptorProxy;->taplusBall:Lmiui/contentcatcher/TaplusBallReceiver;
    if-eqz v1, :done
    const/4 v0, 0x0
    iput-object v0, p0, Lmiui/contentcatcher/InterceptorProxy;->taplusBall:Lmiui/contentcatcher/TaplusBallReceiver;
    :try_start_ball
    iget-object v0, p0, Lmiui/contentcatcher/InterceptorProxy;->mActivityRef:Ljava/lang/ref/WeakReference;
    invoke-virtual {v0}, Ljava/lang/ref/WeakReference;->get()Ljava/lang/Object;
    move-result-object v0
    check-cast v0, Landroid/app/Activity;
    if-eqz v0, :done
    invoke-virtual {v0, v1}, Landroid/content/Context;->unregisterReceiver(Landroid/content/BroadcastReceiver;)V
    :try_end_ball
    .catch Ljava/lang/Exception; {:try_start_ball .. :try_end_ball} :done
    :done
    return-void
.end method

.method final taplusBallClient(Lmiui/contentcatcher/TaplusBallReceiver;Landroid/content/Intent;)Lmiui/contentcatcher/IInterceptor;
    .locals 4
    iget-object v0, p0, Lmiui/contentcatcher/InterceptorProxy;->taplusBall:Lmiui/contentcatcher/TaplusBallReceiver;
    if-ne v0, p1, :reject
    iget-object v0, p0, Lmiui/contentcatcher/InterceptorProxy;->mState:Lmiui/contentcatcher/InterceptorProxy$State;
    sget-object v1, Lmiui/contentcatcher/InterceptorProxy$State;->RESUMED:Lmiui/contentcatcher/InterceptorProxy$State;
    if-ne v0, v1, :reject
    sget-boolean v1, Lmiui/contentcatcher/InterceptorProxy;->mContentExtensionEnabled:Z
    if-eqz v1, :reject
    # Supplier.get() only rechecks this registration, never initializes on the UI thread.
    if-eqz p2, :ready
    iget-object v1, p0, Lmiui/contentcatcher/InterceptorProxy;->mActivityRef:Ljava/lang/ref/WeakReference;
    invoke-virtual {v1}, Ljava/lang/ref/WeakReference;->get()Ljava/lang/Object;
    move-result-object v1
    check-cast v1, Landroid/app/Activity;
    if-eqz v1, :reject
    invoke-static {v1, p2}, Lmiui/contentcatcher/TaplusBallReceiver;->matches(Landroid/app/Activity;Landroid/content/Intent;)Z
    move-result v2
    if-eqz v2, :reject
    iget-object v2, p0, Lmiui/contentcatcher/InterceptorProxy;->mInterceptor:Lmiui/contentcatcher/IInterceptor;
    if-nez v2, :ready
    const-string v2, "TaplusPickedMedia"
    const-string v3, "ball initializing AES for resumed activity"
    invoke-static {v2, v3}, Landroid/util/Log;->i(Ljava/lang/String;Ljava/lang/String;)I
    iget-object v2, p0, Lmiui/contentcatcher/InterceptorProxy;->mHandler:Landroid/os/Handler;
    check-cast v2, Lmiui/contentcatcher/InterceptorHandler;
    invoke-virtual {v2, p0, v1, v0}, Lmiui/contentcatcher/InterceptorHandler;->taplusEnsureBall(Lmiui/contentcatcher/IInterceptorContainer;Landroid/app/Activity;Lmiui/contentcatcher/InterceptorProxy$State;)V
    :ready
    iget-object v0, p0, Lmiui/contentcatcher/InterceptorProxy;->mInterceptor:Lmiui/contentcatcher/IInterceptor;
    return-object v0
    :reject
    const/4 v0, 0x0
    return-object v0
.end method
'''

ENSURE_ARGS = '(Lmiui/contentcatcher/IInterceptorContainer;Landroid/app/Activity;Lmiui/contentcatcher/InterceptorProxy$State;)V'
ENSURE = 'ensureInterceptorCreatedAndReplayState' + ENSURE_ARGS
BALL_HANDLER = f'''
.method final taplusEnsureBall{ENSURE_ARGS}
    .locals 0
    invoke-direct {{p0, p1, p2, p3}}, Lmiui/contentcatcher/InterceptorHandler;->{ENSURE}
    return-void
.end method
'''


def replace_once(text, before, after):
    if text.count(before) != 1:
        raise ValueError(f'Expected one occurrence of {before!r}')
    return text.replace(before, after, 1)


def normalize_labels(method):
    # Baksmali renames labels and inserts blank lines when decoding the wrapper.
    labels = {}

    def rename(match):
        return f':{labels.setdefault(match[0], len(labels))}'

    method = re.sub(r'(?<!\w):[a-z_]\w*', rename, method)
    return [line.strip() for line in method.splitlines() if line.strip()]


def check_installed(path, migrate=False):
    text = path.read_text()
    lines = text.splitlines()
    _, _, wrapper = text.partition(HEADER)
    wrapper, end, _ = wrapper.partition('.end method')
    body = HEADER + wrapper + end
    legacy = migrate and normalize_labels(body) == normalize_labels(LEGACY_WRAPPER)
    if (lines.count(HEADER) != 1 or not end
            or (not legacy and normalize_labels(body) != normalize_labels(WRAPPER))
            or not any(header in lines for header in (NATIVE_HEADER, NATIVE_HEADER.replace('static ', 'static whitelist ')))
            or not any(field in lines for field in (CLIENT_FIELD, CLIENT_FIELD.replace('volatile ', 'volatile whitelist ')))):
        raise ValueError('Installed framework factory does not match the module wrapper')
    if legacy:
        # Older versions rejected the entire client, including non-touch shortcuts.
        policy = re.search(r'^\.method static (?:whitelist )?taplusBlocked\(Landroid/app/Activity;\)Z\n.*?^\.end method',
                           text, re.M | re.S)
        if not policy:
            raise ValueError('Missing legacy AES blacklist check')
        path.write_text(replace_once(text, body, WRAPPER.strip()).replace(policy[0], ''))
    print('已核对现有框架的客户端加载入口和原生 AES 回退')


def patch_ball(directory, check_only=False):
    proxy_path = directory / 'InterceptorProxy.smali'
    handler_path = directory / 'InterceptorHandler.smali'
    receiver_path = directory / 'TaplusBallReceiver.smali'
    proxy = proxy_path.read_text()
    if not handler_path.exists() and (directory / 'InterceptorProxy$H.smali').exists():
        # HyperOS 2 eagerly creates its client, which owns BALL_TOUCH on that ABI.
        if receiver_path.exists() or 'taplusBall' in proxy:
            raise ValueError('Unexpected proxy receiver on eager AES framework')
        return
    handler = handler_path.read_text()
    required = ('.implements Lmiui/contentcatcher/IInterceptorContainer;',
                'mActivityRef:Ljava/lang/ref/WeakReference;', 'mHandler:Landroid/os/Handler;',
                'mState:Lmiui/contentcatcher/InterceptorProxy$State;',
                'mInterceptor:Lmiui/contentcatcher/IInterceptor;', 'mContentExtensionEnabled:Z')
    if (not all(name in proxy for name in required)
            or not re.search(r'^\.method private (?:blacklist )?' + re.escape(ENSURE) + '$', handler, re.M)):
        raise ValueError('Unsupported lazy AES initialization ABI')

    installed = receiver_path.exists() or 'taplusBall' in proxy or 'taplusEnsureBall' in handler
    if installed or check_only:
        if (not receiver_path.is_file() or 'taplusBall:Lmiui/contentcatcher/TaplusBallReceiver;' not in proxy
                or proxy.count('->taplusEnsureBall' + ENSURE_ARGS) != 1
                or handler.count(' taplusEnsureBall' + ENSURE_ARGS) != 1
                or '->' + ENSURE not in handler):
            raise ValueError('Incomplete AES ball receiver patch')
    else:
        proxy = replace_once(proxy, '# instance fields\n', f'# instance fields\n{BALL_FIELD}\n')

    # Resume queues the stock lifecycle and enabled-state updates before registration.
    for event, hook in [('Resume', 'Resume'), ('Pause', 'Pause'), ('Destroy', 'Pause')]:
        match = re.search(r'^\.method public (?:whitelist )?notifyActivity' + event + r'\(\)V\n.*?^\.end method',
                          proxy, re.M | re.S)
        if not match:
            raise ValueError(f'Missing AES activity {event}')
        body = match[0]
        call = f'    invoke-direct {{p0}}, Lmiui/contentcatcher/InterceptorProxy;->taplusBall{hook}()V'
        if installed or check_only:
            if body.count(call) != 1:
                raise ValueError(f'Invalid AES ball hook for {event}')
        else:
            updated = replace_once(body, '    return-void', call + '\n    return-void')
            proxy = proxy[:match.start()] + updated + proxy[match.end():]
    if check_only and BLOCKED in proxy:
        raise ValueError('Legacy AES shortcut blacklist still installed')
    if not check_only:
        if not installed:
            proxy += BALL_PROXY
            handler_path.write_text(handler + BALL_HANDLER)
        elif BLOCKED in proxy:
            guard = (r'    invoke-static \{v0\}, ' + re.escape(BLOCKED) +
                     r'\s+move-result v1\s+if-nez v1, :\w+\s+(?=new-instance v1, Lmiui/contentcatcher/TaplusBallReceiver;)')
            proxy, count = re.subn(guard, '    ', proxy)
            if count != 1:
                raise ValueError('Unexpected legacy AES receiver guard')
        proxy_path.write_text(proxy)
        receiver_path.write_text(BALL_RECEIVER)


def patch(path):
    text = path.read_text()
    if '->taplusCreateNative(' in text:
        raise ValueError('Factory already patched')
    text = replace_once(text, HEADER, NATIVE_HEADER)
    text = replace_once(text, '# static fields\n', f'# static fields\n{CLIENT_FIELD}\n')
    patch_ball(path.parent)
    path.write_text(text + WRAPPER)


def main():
    path = pathlib.Path(sys.argv[1])
    if sys.argv[2:] == ['--migrate-installed']:
        text = path.read_text()
        old = 'const-string v1, "/system/etc/taplus/client.jar"'
        if old in text:
            path.write_text(replace_once(text, old, 'const-string v1, "/dev/taplus/client.jar"'))
        check_installed(path, migrate=True)
        patch_ball(path.parent)
    elif sys.argv[2:] == ['--check-installed']:
        check_installed(path)
        patch_ball(path.parent, check_only=True)
    else:
        patch(path)


if __name__ == '__main__':
    try:
        main()
    except (ValueError, FileNotFoundError) as error:
        print('Unsupported MIUI framework: ' + str(error), file=sys.stderr)
        raise SystemExit(20)
