package com.wxquickreply;

import android.util.Log;

import io.github.libxposed.api.XposedModule;

/** Entry point: only the WeChat process is hooked. */
public final class WxQuickReplyModule extends XposedModule {

	static final String TAG = "WxQuickReply";
	static final String WECHAT_PACKAGE = "com.tencent.mm";

	@Override public void onModuleLoaded(ModuleLoadedParam param) {
		final String process = param.getProcessName();
		if (!WECHAT_PACKAGE.equals(process) && !process.startsWith(WECHAT_PACKAGE + ":")) {
			detach();
			return;
		}
		// Also written to the LSPosed log so a missing module entry is easy to spot.
		log(Log.INFO, TAG, "loaded in " + process + " with " + getFrameworkName() + " API " + getApiVersion());
	}

	@Override public void onPackageReady(PackageReadyParam param) {
		if (!WECHAT_PACKAGE.equals(param.getPackageName())) return;
		WeChatReplyHook.install(this, param.getClassLoader());
	}
}
