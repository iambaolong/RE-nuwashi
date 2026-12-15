package com.wxquickreply;

import android.app.Activity;
import android.app.Application;
import android.app.Notification;
import android.app.Notification.Action;
import android.app.Notification.CarExtender;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Person;
import android.app.RemoteInput;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Bundle;
import android.service.notification.StatusBarNotification;
import android.text.TextUtils;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/**
 * Adds a direct-reply action to WeChat message notifications.
 *
 * <p>WeChat only builds its car-mode conversation when its car gates are open, and on this build those gates are
 * not enough to make it emit {@code android.car.EXTENSIONS}. The reply is therefore synthesised: the talker is
 * taken from the notification's content intent (which WeChat builds with the chat username as an extra), and the
 * typed text is handed to WeChat's own auto-reply receiver.
 */
final class WeChatReplyHook {

	private static final String TAG = WxQuickReplyModule.TAG;
	private static final String ACTION_PROXY_REPLY = "com.wxquickreply.REPLY." + android.os.Process.myPid();
	private static final String EXTRA_TARGET = "target";
	private static final String EXTRA_TALKER = "talker";
	private static final String EXTRA_RESULT_KEY = "result_key";
	private static final String REPLY_LABEL = "回复";

	/** Result key read by WeChat's auto-reply receiver. */
	private static final String WECHAT_REPLY_RESULT_KEY = "key_voice_reply_text";
	private static final String WECHAT_REPLY_ACTION = "com.tencent.mm.permission.MM_AUTO_REPLY_MESSAGE";
	private static final String WECHAT_USERNAME_EXTRA = "key_username";
	private static final String WECHAT_REPLY_RECEIVER = "com.tencent.mm.plugin.auto.service.MMAutoMessageReplyReceiver";
	/** Wrapper around the RemoteInput results bundle; obfuscated name changes between releases. */
	private static final String[] RESULT_HELPERS = {
			"a3.s1", // 8.0.81 / 3240
			"z2.s1", // 8.0.80 / 3220
	};

	/** WeChat obfuscates the car-mode gate holder between releases; a profile is used only if every method matches. */
	private static final String[][] GATE_PROFILES = {
			{"rv1.a", "b", "d", "f"},        // 8.0.81 / 3240
			{"ys1.a", "c", "d", "b"},        // 8.0.80 / 3220
			{"bu1.a", "c", "d", "b"},        // 8.0.80 / 3200
			{"os1.a", "c", "d", "b"},        // 8.0.79 / 3200
			{"lt1.a", "c", "d", "b"},        // 8.0.79 / 3182, 3183
			{"bs1.a", "c", "g", "b"},        // 8.0.78
			{"bs1.a", "e", "g", "c"},        // 8.0.77 / 3141
			{"lq1.a", "e", "h", "c"},        // 8.0.77 / 3160
			{"dm1.a", "f", "h", "c"},        // 8.0.72 / 3100
			{"dn1.a", "f", "h", "c"},        // 8.0.72
	};

	private static final String[] TALKER_KEYS = {
			"Chat_User", "chat_user", "talker", "username", "user_name", "key_username", "conversation_id"
	};

	private static final int MAX_REMEMBERED_INTENTS = 16;
	/** PendingIntent identity is stable because the system caches it per filter, and extras are updated in place. */
	private static final LinkedHashMap<PendingIntent, Intent> sIntentByTarget =
			new LinkedHashMap<PendingIntent, Intent>(MAX_REMEMBERED_INTENTS, 0.75f, true) {
				@Override protected boolean removeEldestEntry(final Map.Entry<PendingIntent, Intent> eldest) {
					return size() > MAX_REMEMBERED_INTENTS;
				}
			};

	private static volatile Context sAppContext;
	private static volatile boolean sGatesReady;
	private static volatile BroadcastReceiver sProxyReceiver;
	private static volatile ClassLoader sLoader;
	/** WeChat loads its runtime code from a Tinker patch class loader, not the APK loader LSPosed hands us. */
	private static volatile ClassLoader sRuntimeLoader;
	private static volatile boolean sRuntimeHooksInstalled;
	private static volatile Class<?> sReplyReceiverClass;
	/** Armed right before a synthetic dispatch; consumed once by the result helper if it returns nothing. */
	private static volatile String sPendingReplyText;
	private static volatile long sPendingReplyAt;
	/**
	 * Every chat notification carrying our reply button, by id. A reply is acknowledged on the card it was typed
	 * on: acknowledging only the most recently posted card leaves the replied card spinning and shows the text as
	 * sent on a different chat's card.
	 */
	private static final Map<Integer, ReplyCard> sReplyCards = new ConcurrentHashMap<>();
	/** System flag on a card that was replied to inline; the system then refuses the app's own cancel. */
	private static final int FLAG_LIFETIME_EXTENDED_BY_DIRECT_REPLY = 0x10000000;
	private static final String EXTRA_SKIP_REPLY = "wxquickreply.acknowledged";

	private static final String SELF_NAME = "我";
	/** WeChat joins the sender with the message via ": " in the notification text. */
	private static final String CHAT_TICKER_SEPARATOR = ": ";
	private static final String GROUP_TALKER_SUFFIX = "@chatroom";
	/** WeChat prefixes the text with the unread count, e.g. "[2条]你好". */
	private static final Pattern UNREAD_COUNT_PREFIX = Pattern.compile("^\\[\\d+(?:条|則)?\\]\\s*");
	private static final int MAX_CONVERSATION_MESSAGES = 20;
	private static final int MAX_CONVERSATIONS = 10;
	/** Transcripts are kept per notification identity, since WeChat reuses one id per conversation. */
	private static final LinkedHashMap<String, ConversationState> sConversations =
			new LinkedHashMap<String, ConversationState>(MAX_CONVERSATIONS, 0.75f, true) {
				@Override protected boolean removeEldestEntry(final Map.Entry<String, ConversationState> eldest) {
					return size() > MAX_CONVERSATIONS;
				}
			};

	private static final int MAX_TRACKED_NOTIFICATIONS = 32;
	/**
	 * WeChat clears a conversation card as soon as its list becomes visible, even when the message was never read.
	 * Cards are therefore remembered per notification id together with their talker, and only released once that
	 * conversation has actually been opened. The state lives in a file because the card may be posted by the push
	 * process while the cancel happens in the main process.
	 */
	private static final LinkedHashMap<Integer, TrackedNotification> sTrackedNotifications =
			new LinkedHashMap<Integer, TrackedNotification>(MAX_TRACKED_NOTIFICATIONS, 0.75f, true) {
				@Override protected boolean removeEldestEntry(final Map.Entry<Integer, TrackedNotification> eldest) {
					return size() > MAX_TRACKED_NOTIFICATIONS;
				}
			};
	/** Ids we are clearing ourselves; the cancel hook has to let those through. */
	private static final Set<Integer> sSelfCancelledIds = new HashSet<>();
	private static final String NOTIFICATION_STATE_FILE = ".wxquickreply.notifications";
	private static Class<?> sLauncherClass;
	private static Class<?> sChatScreenClass;
	private static Method sCurrentScreen;
	/** The chat screen LauncherUI shows, the talker it was opened for, and the talker last tapped in the list. */
	private static Object sShownChatScreen;
	private static String sShownChatTalker;
	private static String sPendingChatTalker;

	private WeChatReplyHook() {}

	static void install(final XposedModule module, final ClassLoader loader) {
		sLoader = loader;
		hookApplicationCreate(module);
		hookPendingIntentBuilders(module);
		hookNotify(module);
		hookNotificationCancel(module);
	}

	/** WeChat classes must be resolved and hooked through the loader its running code actually uses. */
	private static ClassLoader loader() {
		final ClassLoader runtime = sRuntimeLoader;
		return runtime != null ? runtime : sLoader;
	}

	private static void installRuntimeHooks(final XposedModule module, final ClassLoader loader) {
		if (sRuntimeHooksInstalled) return;
		sRuntimeHooksInstalled = true;
		sRuntimeLoader = loader;
		sGatesReady = hookCarModeGates(module, loader);
		sReplyReceiverClass = resolveReplyReceiver(loader);
		hookResultHelper(module, loader);
		hookConversationOpen(module, loader);
	}

	private static Class<?> resolveReplyReceiver(final ClassLoader loader) {
		try {
			return Class.forName(WECHAT_REPLY_RECEIVER, false, loader);
		} catch (final Throwable failure) {
			Log.w(TAG, "reply receiver unavailable", failure);
			return null;
		}
	}

	private static void hookApplicationCreate(final XposedModule module) {
		try {
			final Method onCreate = Application.class.getDeclaredMethod("onCreate");
			module.hook(onCreate).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
				final Object result = chain.proceed(chain.getArgs().toArray());
				final Application application = (Application) chain.getThisObject();
				final Context context = application.getApplicationContext();
				if (context != null && sAppContext == null) {
					sAppContext = context;
					ensureProxyReceiver(context);
					installRuntimeHooks(module, application.getClassLoader());
				}
				return result;
			});
		} catch (final Throwable failure) {
			module.log(Log.ERROR, TAG, "hook Application.onCreate failed", failure);
		}
	}

	/** WeChat's reply receiver only acts in car mode; force its config/car/Auto gates on. */
	private static boolean hookCarModeGates(final XposedModule module, final ClassLoader loader) {
		for (final String[] profile : GATE_PROFILES) {
			try {
				final Class<?> gates = Class.forName(profile[0], false, loader);
				final List<Method> targets = new ArrayList<>();
				for (int i = 1; i < profile.length; i++) {
					final Method method = gates.getDeclaredMethod(profile[i]);
					if (!Modifier.isStatic(method.getModifiers()) || method.getReturnType() != boolean.class)
						throw new NoSuchMethodException(profile[0] + "." + profile[i]);
					targets.add(method);
				}
				for (final Method method : targets) {
					method.setAccessible(true);
					// WeChat only creates the car conversation (and accepts auto replies) while its car-mode
					// gates are open, so keep them open from process start.
					module.hook(method).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
							.intercept(chain -> Boolean.TRUE);
				}
				module.log(Log.INFO, TAG, "car-mode gates hooked: " + gates.getName());
				return true;
			} catch (final Throwable ignored) {
				// Try the next WeChat layout.
			}
		}
		module.log(Log.WARN, TAG, "car-mode gates not found; direct reply stays disabled");
		return false;
	}

	/**
	 * WeChat builds one reusable content PendingIntent per chat and only changes its extras, so the chat username
	 * can be read from the intent that was last passed to {@link PendingIntent#getActivity}.
	 */
	private static void hookPendingIntentBuilders(final XposedModule module) {
		for (final Method method : PendingIntent.class.getDeclaredMethods()) {
			if (!"getActivity".equals(method.getName()) && !"getActivities".equals(method.getName())) continue;
			final Class<?>[] params = method.getParameterTypes();
			int intentIndex = -1;
			for (int i = 0; i < params.length; i++) {
				if (params[i] == Intent.class || params[i] == Intent[].class) {
					intentIndex = i;
					break;
				}
			}
			if (intentIndex < 0) continue;
			final int index = intentIndex;
			try {
				module.hook(method).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
					final Object result = chain.proceed(chain.getArgs().toArray());
					try {
						final Object argument = chain.getArgs().get(index);
						Intent intent = null;
						if (argument instanceof Intent) intent = (Intent) argument;
						else if (argument instanceof Intent[] && ((Intent[]) argument).length > 0)
							intent = ((Intent[]) argument)[0];
						if (result instanceof PendingIntent && intent != null)
							rememberPendingIntent((PendingIntent) result, intent);
					} catch (final Throwable failure) {
						Log.w(TAG, "pending intent capture failed", failure);
					}
					return result;
				});
			} catch (final Throwable failure) {
				module.log(Log.WARN, TAG, "hook " + method + " failed", failure);
			}
		}
	}

	private static void rememberPendingIntent(final PendingIntent target, final Intent intent) {
		synchronized (sIntentByTarget) {
			sIntentByTarget.put(target, intent);
		}
	}

	/** WeChat reads the reply text through this helper; when it yields nothing, hand it the armed text. */
	private static void hookResultHelper(final XposedModule module, final ClassLoader loader) {
		for (final String candidate : RESULT_HELPERS) {
			try {
				final Class<?> helper = Class.forName(candidate, false, loader);
				final Method resolve = helper.getDeclaredMethod("b", Intent.class);
				module.hook(resolve).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
					final Object result = chain.proceed(chain.getArgs().toArray());
					if (result instanceof Bundle) return result;
					final Object argument = chain.getArgs().get(0);
					if (!(argument instanceof Intent)
							|| !WECHAT_REPLY_ACTION.equals(((Intent) argument).getAction())) return result;
					final String pending = takePendingReply();
					if (pending == null) return result;
					final Bundle injected = new Bundle();
					injected.putCharSequence(WECHAT_REPLY_RESULT_KEY, pending);
					return injected;
				});
				module.log(Log.INFO, TAG, "result helper hooked: " + candidate);
				return;
			} catch (final Throwable ignored) {
				// Try the next WeChat layout.
			}
		}
		module.log(Log.WARN, TAG, "hook result helper failed");
	}

	private static void hookNotify(final XposedModule module) {
		try {
			final Method notify = NotificationManager.class.getDeclaredMethod(
					"notify", String.class, int.class, Notification.class);
			module.hook(notify).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
				final Object[] args = chain.getArgs().toArray();
				try {
					final Notification notification = (Notification) args[2];
					final Notification injected = injectReplyAction((String) args[0], (int) args[1], notification);
					if (injected != null) args[2] = injected;
				} catch (final Throwable failure) {
					module.log(Log.WARN, TAG, "inject reply action failed", failure);
				}
				return chain.proceed(args);
			});
		} catch (final Throwable failure) {
			module.log(Log.ERROR, TAG, "hook NotificationManager.notify failed", failure);
		}
	}

	/**
	 * WeChat drops every message card while its conversation list is being shown, which also removes cards whose
	 * messages were never read. A card is therefore only allowed to be cancelled once its own chat was opened.
	 */
	private static void hookNotificationCancel(final XposedModule module) {
		try {
			final Method tagged = NotificationManager.class.getDeclaredMethod(
					"cancel", String.class, int.class);
			module.hook(tagged).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
				if (keepUnreadChatNotification((int) chain.getArgs().get(1))) return null;
				sReplyCards.remove((int) chain.getArgs().get(1));
				return chain.proceed(chain.getArgs().toArray());
			});
		} catch (final Throwable failure) {
			module.log(Log.ERROR, TAG, "hook NotificationManager.cancel(tag,id) failed", failure);
		}
		try {
			final Method byId = NotificationManager.class.getDeclaredMethod("cancel", int.class);
			module.hook(byId).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
				if (keepUnreadChatNotification((int) chain.getArgs().get(0))) return null;
				sReplyCards.remove((int) chain.getArgs().get(0));
				return chain.proceed(chain.getArgs().toArray());
			});
		} catch (final Throwable failure) {
			module.log(Log.ERROR, TAG, "hook NotificationManager.cancel(id) failed", failure);
		}
	}

	/**
	 * A chat opened from the conversation list is not an activity of its own: LauncherUI shows it as one of its
	 * screens. Returning from the recents screen therefore resumes LauncherUI, whose own resume clears every card.
	 * The screen on top is tied to the talker the chat was opened for, so a resume with that same screen on top
	 * means the chat is being looked at again. WeChat reads the same screen through getCurrentFragmet() and tests
	 * it against BaseChattingUIFragment to tell whether a chat is showing.
	 */
	private static void hookLauncherLifecycle(final XposedModule module, final ClassLoader loader) {
		try {
			sLauncherClass = Class.forName("com.tencent.mm.ui.LauncherUI", false, loader);
			sChatScreenClass = Class.forName("com.tencent.mm.ui.chatting.BaseChattingUIFragment", false, loader);
			sCurrentScreen = sLauncherClass.getDeclaredMethod("getCurrentFragmet");
		} catch (final Throwable failure) {
			module.log(Log.ERROR, TAG, "LauncherUI lookup failed", failure);
			return;
		}
		for (final String moment : new String[] {"onPause", "onResume"}) {
			try {
				final Method lifecycle = sLauncherClass.getDeclaredMethod(moment);
				module.hook(lifecycle).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
					final Object result = chain.proceed(chain.getArgs().toArray());
					try {
						trackShownChat(chain.getThisObject(), moment);
					} catch (final Throwable failure) {
						Log.w(TAG, "tracking the chat on screen failed at " + moment, failure);
					}
					return result;
				});
			} catch (final Throwable failure) {
				module.log(Log.WARN, TAG, "hook LauncherUI." + moment + " failed", failure);
			}
		}
		module.log(Log.INFO, TAG, "LauncherUI lifecycle hook installed");
	}

	/** Keeps the chat screen LauncherUI is showing tied to the talker its chat was opened for. */
	private static void trackShownChat(final Object launcher, final String moment)
			throws IllegalAccessException, InvocationTargetException {
		final Object screen = sCurrentScreen.invoke(launcher);
		final boolean chatOnTop = screen != null && sChatScreenClass.isInstance(screen);
		final String tapped = sPendingChatTalker;
		sPendingChatTalker = null;
		if (!chatOnTop) {
			// The conversation list, or anything else, replaced the chat: the tie to its talker no longer holds.
			sShownChatScreen = null;
			sShownChatTalker = null;
			return;
		}
		if (screen != sShownChatScreen) {
			// Another chat screen took over. Its talker is only known when it is the one that was just tapped.
			sShownChatScreen = tapped == null ? null : screen;
			sShownChatTalker = tapped;
			if (tapped != null) Log.i(TAG, "chat on screen " + tapped + " at LauncherUI." + moment);
		}
		if (sShownChatTalker != null && "onResume".equals(moment)) {
			markChatOpened(sShownChatTalker, "LauncherUI.onResume");
		}
	}

	/** Remembers the talker of a freshly posted chat card; a new message makes it unread again. */
	private static void trackChatNotification(final int id, final String talker) {
		synchronized (sTrackedNotifications) {
			readNotificationState();
			final TrackedNotification existing = sTrackedNotifications.get(id);
			if (existing != null && talker.equals(existing.talker) && !existing.opened) return;
			sTrackedNotifications.remove(id);
			sTrackedNotifications.put(id, new TrackedNotification(id, talker));
			writeNotificationState();
		}
		Log.i(TAG, "tracked notification " + id + " -> " + talker);
	}

	/** Whether this app still has a card posted under this tag and id. */
	private static boolean isCardActive(final NotificationManager manager, final String tag, final int id) {
		final StatusBarNotification[] posted = manager.getActiveNotifications();
		if (posted != null) for (final StatusBarNotification card : posted) {
			if (card.getId() == id && TextUtils.equals(tag, card.getTag())) return true;
		}
		return false;
	}

	/** Whether this cancel targets a chat card whose conversation has not been opened yet. */
	private static boolean keepUnreadChatNotification(final int id) {
		synchronized (sSelfCancelledIds) {
			if (sSelfCancelledIds.contains(id)) return false;
		}
		synchronized (sTrackedNotifications) {
			readNotificationState();
			final TrackedNotification tracked = sTrackedNotifications.get(id);
			if (tracked == null || tracked.opened) return false;
			Log.i(TAG, "keeping unread notification " + id + " for " + tracked.talker);
			return true;
		}
	}

	/**
	 * One of WeChat's read entry points fired for this talker; its card may go away now. The entry point is named in
	 * the log so a missed clear can be traced to the signal that did or did not arrive.
	 */
	private static void markChatOpened(final String talker, final String signal) {
		final List<Integer> ids = new ArrayList<>();
		final int derivedId = talker.hashCode();
		synchronized (sTrackedNotifications) {
			readNotificationState();
			for (final TrackedNotification tracked : sTrackedNotifications.values()) {
				// The card id itself is derived from the talker, so it matches even when the names differ.
				if (!talker.equals(tracked.talker) && tracked.id != derivedId) continue;
				tracked.opened = true;
				ids.add(tracked.id);
			}
			// Only cards that were tracked here are cleared. Cancelling the derived id blindly could remove another
			// chat's card, which shows up as a missing notification.
			writeNotificationState();
		}
		Log.i(TAG, "conversation opened " + talker + " via " + signal + ", clearing " + ids);
		final Context context = sAppContext;
		if (context == null) return;
		final NotificationManager manager =
				(NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
		if (manager == null) return;
		for (final int id : ids) {
			synchronized (sSelfCancelledIds) {
				sSelfCancelledIds.add(id);
			}
			final ReplyCard card = sReplyCards.get(id);
			try {
				manager.cancel(id);
				// The system keeps a card that was replied to inline; posting it again without that mark may release it.
				if (card != null && isCardActive(manager, card.tag, id)) {
					Log.w(TAG, "card " + id + " is still shown after cancel, posting it again to release it");
					manager.notify(card.tag, id, card.notification);
					manager.cancel(id);
				}
				if (isCardActive(manager, card == null ? null : card.tag, id)) {
					Log.w(TAG, "card " + id + " is still shown after cancel");
				}
			} catch (final Throwable failure) {
				Log.w(TAG, "clearing opened notification failed", failure);
			} finally {
				synchronized (sSelfCancelledIds) {
					sSelfCancelledIds.remove(id);
				}
			}
		}
	}

	/**
	 * WeChat marks a conversation read in these two places, and both hand over the talker. They are the reliable
	 * signal that a card may be cleared, because the notification may carry no usable talker of its own.
	 */
	private static void hookConversationOpen(final XposedModule module, final ClassLoader loader) {
		try {
			final Method read = Class.forName("com.tencent.mm.booter.notification.x", false, loader)
					.getDeclaredMethod("h", String.class);
			read.setAccessible(true);
			module.hook(read).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
				final Object talker = chain.getArgs().get(0);
				if (talker instanceof String) markChatOpened((String) talker, "x.h");
				return chain.proceed(chain.getArgs().toArray());
			});
			module.log(Log.INFO, TAG, "conversation-read hook installed");
		} catch (final Throwable failure) {
			module.log(Log.WARN, TAG, "conversation-read hook failed", failure);
		}
		try {
			final Method startChatting = Class.forName("com.tencent.mm.ui.LauncherUI", false, loader)
					.getDeclaredMethod("startChatting", String.class, Bundle.class, boolean.class);
			startChatting.setAccessible(true);
			module.hook(startChatting).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
				final Object talker = chain.getArgs().get(0);
				if (talker instanceof String) {
					// The chat screen this opens is tied to the talker once LauncherUI is next paused or resumed.
					sPendingChatTalker = (String) talker;
					markChatOpened((String) talker, "startChatting");
				}
				return chain.proceed(chain.getArgs().toArray());
			});
			module.log(Log.INFO, TAG, "startChatting hook installed");
		} catch (final Throwable failure) {
			module.log(Log.WARN, TAG, "startChatting hook failed", failure);
		}
		hookLauncherLifecycle(module, loader);
	}

	/** State is shared through a file because posting and cancelling may happen in different processes. */
	private static File notificationStateFile() {
		final Context context = sAppContext;
		return context == null ? null : new File(context.getFilesDir(), NOTIFICATION_STATE_FILE);
	}

	/** Always re-read: another WeChat process may have posted a card since this one last looked. */
	private static void readNotificationState() {
		sTrackedNotifications.clear();
		final File file = notificationStateFile();
		if (file == null || !file.isFile()) return;
		try (BufferedReader reader = new BufferedReader(new FileReader(file))) {
			String line;
			while ((line = reader.readLine()) != null) {
				final String[] parts = line.split("\t", 3);
				if (parts.length != 3) continue;
				final int id = Integer.parseInt(parts[0]);
				sTrackedNotifications.put(id, new TrackedNotification(id, parts[2], "1".equals(parts[1])));
			}
		} catch (final Throwable ignored) {
			// A missing or damaged state file only means nothing is remembered yet.
		}
	}

	private static void writeNotificationState() {
		final File file = notificationStateFile();
		if (file == null) return;
		final StringBuilder state = new StringBuilder();
		for (final TrackedNotification tracked : sTrackedNotifications.values()) {
			state.append(tracked.id).append('\t').append(tracked.opened ? '1' : '0')
					.append('\t').append(tracked.talker).append('\n');
		}
		try (Writer writer = new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8)) {
			writer.write(state.toString());
		} catch (final IOException failure) {
			Log.w(TAG, "notification state save failed", failure);
		}
	}

	private static Notification injectReplyAction(final String tag, final int id, final Notification notification) {
		if (notification == null || notification.extras == null) return null;
		if (notification.extras.getBoolean(EXTRA_SKIP_REPLY, false)) return null;
		final Context context = sAppContext;
		if (context == null) return null;

		// Preferred path: reuse the reply channel WeChat itself attaches when car mode is active.
		final CarExtender.UnreadConversation car = new CarExtender(notification).getUnreadConversation();
		final PendingIntent nativeReply = car == null ? null : car.getReplyPendingIntent();
		final Action reply;
		if (nativeReply != null) {
			final RemoteInput source = car.getRemoteInput();
			final String resultKey = source != null && source.getResultKey() != null
					? source.getResultKey() : WECHAT_REPLY_RESULT_KEY;
			final RemoteInput input = new RemoteInput.Builder(resultKey)
					.setAllowFreeFormInput(true).setLabel(REPLY_LABEL).build();
			reply = new Action.Builder(null, REPLY_LABEL, proxyReply(context, id, nativeReply, null, resultKey))
					.addRemoteInput(input).setAllowGeneratedReplies(true).build();
		} else {
			// Without WeChat's own reply channel there is nothing safe to attach. The synthetic path needs the chat's
			// talker, and with a wrong one the text lands in another conversation, so the card is left untouched.
			Log.i(TAG, "no native reply channel on " + id + ", leaving the card untouched");
			return null;
		}

		// WeChat only shows the newest message; rebuild the notification as a conversation transcript.
		final boolean chat = nativeReply != null || isChatTicker(notification.tickerText);
		final ConversationState state = chat ? updateConversation(tag, id, notification) : null;
		final Notification decorated = state == null ? null : renderConversation(context, state, notification);
		final Notification target = decorated != null ? decorated : notification;
		target.actions = mergeReplyAction(target.actions, reply);
		target.flags &= ~FLAG_LIFETIME_EXTENDED_BY_DIRECT_REPLY;
		sReplyCards.put(id, new ReplyCard(id, tag, target, state));
		return target;
	}

	/** Adds the newest incoming message to the transcript kept for this notification. */
	private static ConversationState updateConversation(final String tag, final int id, final Notification source) {
		final String key = (tag == null ? "" : tag) + '#' + id;
		final String talker = resolveTalker(source);
		// Remember the conversation behind this card so WeChat's clear-on-open can be ignored for it.
		if (talker != null) trackChatNotification(id, talker);
		final boolean group = talker != null && talker.endsWith(GROUP_TALKER_SUFFIX);
		String title = text(source.extras.getCharSequence(Notification.EXTRA_TITLE));
		// 1:1 cards occasionally omit the title, but their ticker ("name: text") still carries the contact.
		// For groups the ticker prefix is a member name, never the group name, so it is not a fallback there.
		if (title == null && !group) title = titleFromTicker(source.tickerText);
		if (title == null) return null;
		// A swiped-away or read card is gone from the shade; its transcript must not leak into the next one.
		final boolean active = isNotificationActive(tag, id);
		final ConversationState state;
		synchronized (sConversations) {
			ConversationState existing = sConversations.get(key);
			// The same notification id may also be reused for another chat after the old card is gone.
			if (existing != null && (!active
					|| existing.talker != null && talker != null && !existing.talker.equals(talker))) {
				sConversations.remove(key);
				existing = null;
			}
			if (existing == null) {
				existing = new ConversationState(key, tag, id);
				sConversations.put(key, existing);
			}
			existing.talker = talker != null ? talker : existing.talker;
			existing.title = title;
			existing.group = group;
			// Rebuilds must start from WeChat's own card: our rebuilt one may no longer carry the title.
			existing.source = source;
			final Icon avatar = source.getLargeIcon();
			if (avatar != null) existing.avatar = avatar;
			state = existing;
		}

		final ChatMessage incoming = parseIncoming(source, state.title, group);
		if (incoming == null) return state;
		synchronized (state.messages) {
			final ChatMessage last = state.messages.isEmpty()
					? null : state.messages.get(state.messages.size() - 1);
			// A re-post of the same message must not add a duplicate row.
			final boolean duplicate = last != null && !last.outgoing
					&& TextUtils.equals(last.text, incoming.text)
					&& (incoming.time <= 0 || last.time == incoming.time);
			if (!duplicate) {
				state.messages.add(incoming.time > 0 ? incoming
						: new ChatMessage(incoming.text, System.currentTimeMillis(), false, incoming.sender));
				trimMessages(state);
			}
		}
		return state;
	}

	private static ChatMessage parseIncoming(final Notification source, final String title, final boolean group) {
		final CharSequence raw = source.extras.getCharSequence(Notification.EXTRA_TEXT);
		if (raw == null || raw.length() == 0) return null;
		String body = UNREAD_COUNT_PREFIX.matcher(raw.toString()).replaceFirst("");
		String sender = null;
		final int colon = body.indexOf(CHAT_TICKER_SEPARATOR);
		if (colon > 0) {
			final String prefix = body.substring(0, colon);
			if (group || prefix.equals(title)) {
				sender = prefix;
				body = body.substring(colon + CHAT_TICKER_SEPARATOR.length());
			}
		}
		if (body.length() == 0) return null;
		return new ChatMessage(body, source.when, false, sender);
	}

	/** Builds a MessagingStyle card so every message of the conversation is visible. */
	private static Notification renderConversation(final Context context, final ConversationState state,
			final Notification source) {
		if (state.messages.isEmpty()) return null;
		try {
			final Notification.MessagingStyle style =
					new Notification.MessagingStyle(new Person.Builder().setName(SELF_NAME).build());
			style.setGroupConversation(state.group);
			if (state.group) style.setConversationTitle(state.title);
			final Person peer;
			if (state.group) {
				peer = null;
			} else {
				final Person.Builder builder = new Person.Builder().setName(state.title);
				if (state.avatar != null) builder.setIcon(state.avatar);
				peer = builder.build();
			}
			for (final ChatMessage message : state.messages) {
				final Person sender;
				if (message.outgoing) sender = null;
				else if (!TextUtils.isEmpty(message.sender))
					sender = new Person.Builder().setName(message.sender).build();
				else sender = peer != null ? peer : new Person.Builder().setName("未知发送者").build();
				style.addMessage(message.text, message.time, sender);
			}
			final Notification.Builder builder =
					Notification.Builder.recoverBuilder(context, state.source != null ? state.source : source);
			// MessagingStyle may clear the content title; the header must always name the conversation.
			return builder.setStyle(style).setContentTitle(state.title).build();
		} catch (final Throwable failure) {
			Log.w(TAG, "conversation render failed", failure);
			return null;
		}
	}

	/** Trimmed title text, or null when the card carries no usable name. */
	private static String text(final CharSequence value) {
		if (value == null) return null;
		final String trimmed = value.toString().trim();
		return trimmed.isEmpty() ? null : trimmed;
	}

	/** Reads the contact/group name from a ticker such as "张三: 你好". */
	private static String titleFromTicker(final CharSequence ticker) {
		if (ticker == null) return null;
		final String body = UNREAD_COUNT_PREFIX.matcher(ticker.toString()).replaceFirst("");
		final int colon = body.indexOf(CHAT_TICKER_SEPARATOR);
		return colon > 0 ? text(body.substring(0, colon)) : null;
	}

	private static void trimMessages(final ConversationState state) {
		while (state.messages.size() > MAX_CONVERSATION_MESSAGES) state.messages.remove(0);
	}

	private static boolean isChatTicker(final CharSequence ticker) {
		if (ticker == null) return false;
		for (int i = 1; i < ticker.length(); i++) if (ticker.charAt(i) == ':') return true;
		return false;
	}

	/** Whether WeChat's card for this conversation is still in the notification shade. */
	private static boolean isNotificationActive(final String tag, final int id) {
		final Context context = sAppContext;
		if (context == null) return true;
		try {
			final NotificationManager manager =
					(NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
			if (manager == null) return true;
			for (final android.service.notification.StatusBarNotification active : manager.getActiveNotifications()) {
				if (active.getId() == id && TextUtils.equals(tag, active.getTag())) return true;
			}
			return false;
		} catch (final Throwable failure) {
			// Never drop a transcript because the status query failed.
			return true;
		}
	}

	/**
	 * SystemUI keeps the inline-reply spinner until the owning app re-posts the notification. Re-post the same
	 * notification including our own message and the reply action, so it can be replied to again.
	 */
	private static void acknowledgeReply(final Context context, final int id, final CharSequence reply) {
		final ReplyCard card = sReplyCards.get(id);
		final Notification notification = card == null ? null : card.notification;
		if (notification == null) return;
		try {
			Notification updated = null;
			final ConversationState state = card.state;
			if (state != null && reply != null && reply.length() > 0) {
				synchronized (state.messages) {
					state.messages.add(new ChatMessage(reply, System.currentTimeMillis(), true, null));
					trimMessages(state);
				}
				updated = renderConversation(context, state, state.source != null ? state.source : notification);
			}
			if (updated == null) {
				updated = notification.clone();
				if (state == null) {
					final List<Action> kept = new ArrayList<>();
					if (updated.actions != null) for (final Action action : updated.actions) {
						if (findFreeFormRemoteInput(action) == null) kept.add(action);
					}
					updated.actions = kept.toArray(new Action[0]);
				}
			}
			// The rebuild starts from WeChat's raw card, which has no reply action; keep ours so it never vanishes.
			final Action previousReply = findReplyAction(notification.actions);
			if (previousReply != null) updated.actions = mergeReplyAction(updated.actions, previousReply);
			updated.extras.putBoolean(EXTRA_SKIP_REPLY, true);
			updated.flags |= Notification.FLAG_ONLY_ALERT_ONCE;
			updated.flags &= ~FLAG_LIFETIME_EXTENDED_BY_DIRECT_REPLY;
			final NotificationManager manager =
					(NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
			if (manager == null) return;
			manager.notify(card.tag, id, updated);
			card.notification = updated;
		} catch (final Throwable failure) {
			Log.w(TAG, "reply acknowledge failed", failure);
		}
	}

	/**
	 * The chat a card belongs to. Only the card's own content intent is trusted: picking any intent seen so far
	 * returns another chat's talker as soon as two cards exist, which clears the wrong card and, on the synthetic
	 * reply path, types the text into the wrong conversation.
	 */
	private static String resolveTalker(final Notification notification) {
		final PendingIntent content = notification.contentIntent;
		if (content == null) return null;
		final Intent source;
		synchronized (sIntentByTarget) {
			source = sIntentByTarget.get(content);
		}
		return source == null ? null : extractTalker(source.getExtras());
	}

	private static String extractTalker(final Bundle extras) {
		if (extras == null) return null;
		for (final String key : TALKER_KEYS) {
			final CharSequence value = readString(extras, key);
			if (value != null && value.length() > 0) return value.toString();
		}
		return null;
	}

	private static CharSequence readString(final Bundle extras, final String key) {
		try {
			final Object value = extras.get(key);
			return value instanceof CharSequence ? (CharSequence) value : null;
		} catch (final Throwable ignored) {
			return null;
		}
	}

	/** Keep every non-reply action and expose exactly one reply action. */
	private static Action[] mergeReplyAction(final Action[] existing, final Action reply) {
		final List<Action> merged = new ArrayList<>();
		merged.add(reply);
		if (existing != null) for (final Action action : existing) {
			if (findFreeFormRemoteInput(action) == null) merged.add(action);
		}
		return merged.toArray(new Action[0]);
	}

	/** The reply action of an already-decorated card, if it still has one. */
	private static Action findReplyAction(final Action[] actions) {
		if (actions == null) return null;
		for (final Action action : actions)
			if (findFreeFormRemoteInput(action) != null) return action;
		return null;
	}

	private static RemoteInput findFreeFormRemoteInput(final Action action) {
		if (action == null || action.actionIntent == null) return null;
		final RemoteInput[] inputs = action.getRemoteInputs();
		if (inputs == null) return null;
		for (final RemoteInput input : inputs)
			if (input != null && input.getAllowFreeFormInput()) return input;
		return null;
	}

	/** A mutable local pending intent, so SystemUI can deliver the typed text to us. */
	private static PendingIntent proxyReply(final Context context, final int id, final PendingIntent target,
			final String talker, final String resultKey) {
		final Intent proxy = new Intent(ACTION_PROXY_REPLY)
				.setPackage(context.getPackageName())
				.setData(Uri.fromParts("id", Integer.toString(id), null))
				.putExtra(EXTRA_RESULT_KEY, resultKey);
		if (target != null) proxy.putExtra(EXTRA_TARGET, target);
		if (talker != null) proxy.putExtra(EXTRA_TALKER, talker);
		return PendingIntent.getBroadcast(context, 0, proxy,
				PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
	}

	private static synchronized void ensureProxyReceiver(final Context context) {
		if (sProxyReceiver != null) return;
		final BroadcastReceiver receiver = new BroadcastReceiver() {
			@Override public void onReceive(final Context ctx, final Intent intent) {
				// The card this button belongs to is the one the reply must be acknowledged on.
				final int id = Integer.parseInt(intent.getData().getSchemeSpecificPart());
				final Bundle results = RemoteInput.getResultsFromIntent(intent);
				final String resultKey = intent.getStringExtra(EXTRA_RESULT_KEY);
				if (results == null || resultKey == null) {
					// A submitted reply always needs the owning card re-posted, or its spinner never stops.
					acknowledgeReply(ctx, id, null);
					return;
				}
				final CharSequence text = results.getCharSequence(resultKey);
				if (text == null || text.length() == 0) return;

				final String talker = intent.getStringExtra(EXTRA_TALKER);
				if (talker != null) {
					acknowledgeReply(ctx, id, dispatchSyntheticReply(ctx, talker, text) ? text : null);
					return;
				}
				final PendingIntent target = intent.getParcelableExtra(EXTRA_TARGET, PendingIntent.class);
				if (target == null) {
					acknowledgeReply(ctx, id, null);
					return;
				}
				final Intent fill = new Intent()
						.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
						.setPackage(target.getCreatorPackage());
				RemoteInput.addResultsToIntent(new RemoteInput[]{new RemoteInput.Builder(resultKey).build()},
						fill, results);
				try {
					target.send(ctx, 0, fill);
					// WeChat takes over from here; whether it really sends is not visible from this process.
					Log.i(TAG, "reply for card " + id + " handed to WeChat");
					acknowledgeReply(ctx, id, text);
				} catch (final PendingIntent.CanceledException failure) {
					Log.w(TAG, "native reply dispatch failed", failure);
					acknowledgeReply(ctx, id, null);
				}
			}
		};
		final IntentFilter filter = new IntentFilter(ACTION_PROXY_REPLY);
		filter.addDataScheme("id");
		// The system sends this intent on our behalf, so it is not addressed to our package and a non-exported
		// receiver would silently drop every reply.
		context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
		sProxyReceiver = receiver;
	}

	/** Hands the typed text to WeChat's own auto-reply receiver, bypassing the broadcast permission. */
	private static boolean dispatchSyntheticReply(final Context context, final String talker, final CharSequence text) {
		sPendingReplyText = text.toString();
		sPendingReplyAt = android.os.SystemClock.elapsedRealtime();
		try {
			ensureServiceManagerInitialized(context);
			ensureKernelInitialized(context);
			final Class<?> receiverClass = sReplyReceiverClass != null ? sReplyReceiverClass
					: Class.forName(WECHAT_REPLY_RECEIVER, false, loader());
			final Intent reply = new Intent(WECHAT_REPLY_ACTION)
					.setPackage(context.getPackageName())
					.putExtra(WECHAT_USERNAME_EXTRA, talker)
					.putExtra("reply_content", text.toString());
			final Bundle results = new Bundle();
			results.putCharSequence(WECHAT_REPLY_RESULT_KEY, text);
			RemoteInput.addResultsToIntent(
					new RemoteInput[]{new RemoteInput.Builder(WECHAT_REPLY_RESULT_KEY)
							.setAllowFreeFormInput(true).build()},
					reply, results);
			final Object instance = receiverClass.getDeclaredConstructor().newInstance();
			final Method onReceive = receiverClass.getMethod("onReceive", Context.class, Intent.class);
			onReceive.invoke(instance, context, reply);
			return true;
		} catch (final Throwable failure) {
			Log.w(TAG, "synthetic reply failed talker=" + talker, failure);
			return false;
		}
	}

	/** Single-use, short-lived text for the result helper fallback. */
	private static String takePendingReply() {
		final String text = sPendingReplyText;
		if (text == null) return null;
		sPendingReplyText = null;
		if (android.os.SystemClock.elapsedRealtime() - sPendingReplyAt > 15_000L) return null;
		return text;
	}

	/** MMKernel holder and process profile; obfuscated names change between releases. */
	private static final String[][] KERNEL_PROFILES = {
			{"jr0.i1", "nr0.c"}, // 8.0.81 / 3240
			{"zp0.j1", "dq0.c"}, // 8.0.80 / 3220
	};

	/** The reply send path needs MMKernel; a headless process may never have initialised it. */
	private static boolean ensureKernelInitialized(final Context context) {
		for (final String[] profile : KERNEL_PROFILES) {
			try {
				final Class<?> kernel = Class.forName(profile[0], false, loader());
				final java.lang.reflect.Field instanceField = kernel.getField("m");
				if (instanceField.get(null) != null) return true;
				final Application application = (Application) context.getApplicationContext();
				final Class<?> profileClass = Class.forName(profile[1], false, loader());
				Object processProfile;
				try {
					processProfile = Class.forName("com.tencent.mm.legacy.app.WeChatSplash", false, loader())
							.getMethod("profile").invoke(null);
				} catch (final Throwable failure) {
					processProfile = null;
				}
				if (processProfile == null) {
					// The splash class holds the profile only in its own class loader; rebuild the same descriptor.
					processProfile = newProfile(profileClass, application);
				}
				if (processProfile == null) {
					Log.w(TAG, "MMKernel init skipped: no process profile");
					return false;
				}
				kernel.getMethod("h", profileClass).invoke(null, processProfile);
				return instanceField.get(null) != null;
			} catch (final Throwable failure) {
				Log.w(TAG, "MMKernel init failed for " + profile[0], failure);
			}
		}
		return false;
	}

	/** Builds a process profile from a (String, Application) constructor, including inherited ones. */
	private static Object newProfile(final Class<?> profileClass, final Application application) {
		for (Class<?> type = profileClass; type != null && type != Object.class; type = type.getSuperclass()) {
			for (final java.lang.reflect.Constructor<?> constructor : type.getDeclaredConstructors()) {
				final Class<?>[] params = constructor.getParameterTypes();
				final Object[] args = new Object[params.length];
				boolean usable = true;
				for (int i = 0; i < params.length; i++) {
					if (params[i] == String.class) args[i] = application.getProcessName();
					else if (params[i] == Application.class) args[i] = application;
					else usable = false;
				}
				if (!usable) continue;
				try {
					constructor.setAccessible(true);
					return constructor.newInstance(args);
				} catch (final Throwable failure) {
					Log.w(TAG, "profile constructor " + constructor + " failed", failure);
				}
			}
		}
		return null;
	}

	/** Feature-service manager, registry and provider; obfuscated names change between releases. */
	private static final String[][] SERVICE_PROFILES = {
			// manager, registry, service enum, holder enum, provider base, holder interface
			{"dn5.n0", "ct.g", "ct.o2", "com.tencent.mm.app.m0", "dn5.y", "fn5.a"}, // 8.0.81 / 3240
			{"fi5.n0", "us.g", "us.n2", "com.tencent.mm.app.l0", "fi5.y", "hi5.a"}, // 8.0.80 / 3220
	};

	/**
	 * WeChat's reply receiver resolves its send service through the feature-service manager, which this
	 * process may never have initialised. Set it up the same way WeChat's own application bootstrap does.
	 */
	private static boolean ensureServiceManagerInitialized(final Context context) {
		for (final String[] profile : SERVICE_PROFILES) {
			try {
				final Class<?> manager = Class.forName(profile[0], false, loader());
				final java.lang.reflect.Field readyField = manager.getDeclaredField("f");
				readyField.setAccessible(true);
				final boolean[] ready = (boolean[]) readyField.get(null);
				if (ready != null && ready.length > 0 && ready[0]) return true;

				final Application application = (Application) context.getApplicationContext();
				final Class<?> registry = Class.forName(profile[1], false, loader());
				final java.lang.reflect.Field applicationField = registry.getField("c");
				if (applicationField.get(null) == null) applicationField.set(null, application);
				final Object[] services = (Object[]) registry.getField("a").get(null);
				if (services != null && services.length > 0 && services[0] == null) {
					services[0] = Class.forName(profile[2], false, loader()).getField("e").get(null);
				}
				final java.lang.reflect.Field holderField = registry.getField("b");
				Object holder = holderField.get(null);
				if (holder == null) {
					holder = Class.forName(profile[3], false, loader()).getField("d").get(null);
					holderField.set(null, holder);
				}

				final Class<?> yClass = Class.forName(profile[4], false, loader());
				Object provider = null;
				try {
					final Object lazy = Class.forName("com.tencent.mm.app.k0", false, loader()).getField("d").get(null);
					if (lazy != null) provider = lazy.getClass().getMethod("b").invoke(lazy);
				} catch (final Throwable failure) {
					Log.w(TAG, "service provider unavailable", failure);
				}
				if (provider == null) {
					Log.w(TAG, "service manager init skipped: no service provider");
					return false;
				}

				final Class<?> holderClass = Class.forName(profile[5], false, loader());
				final Method initialize = manager.getDeclaredMethod("d", Application.class, yClass, holderClass);
				initialize.invoke(null, application, provider, holder);
				final boolean[] after = (boolean[]) readyField.get(null);
				return after != null && after.length > 0 && after[0];
			} catch (final Throwable failure) {
				Log.w(TAG, "service manager init failed for " + profile[0], failure);
			}
		}
		return false;
	}

	/** A posted chat card plus the talker it belongs to, and whether that chat has been opened since. */
	private static final class TrackedNotification {
		final int id;
		final String talker;
		boolean opened;

		TrackedNotification(final int id, final String talker) {
			this(id, talker, false);
		}

		TrackedNotification(final int id, final String talker, final boolean opened) {
			this.id = id;
			this.talker = talker;
			this.opened = opened;
		}
	}

	/** One row of a conversation transcript. */
	private static final class ChatMessage {
		final CharSequence text;
		final long time;
		final boolean outgoing;
		final String sender;

		ChatMessage(final CharSequence text, final long time, final boolean outgoing, final String sender) {
			this.text = text;
			this.time = time;
			this.outgoing = outgoing;
			this.sender = sender;
		}
	}

	/** Everything remembered for one WeChat conversation notification. */
	/** A chat notification carrying our reply button. */
	private static final class ReplyCard {
		final int id;
		final String tag;
		final ConversationState state;
		Notification notification;

		ReplyCard(final int id, final String tag, final Notification notification, final ConversationState state) {
			this.id = id;
			this.tag = tag;
			this.notification = notification;
			this.state = state;
		}
	}

	private static final class ConversationState {
		final String key;
		final String tag;
		final int id;
		final List<ChatMessage> messages = new ArrayList<>();
		String talker;
		String title;
		boolean group;
		Icon avatar;
		/** Latest card posted by WeChat, kept as the render template. */
		Notification source;

		ConversationState(final String key, final String tag, final int id) {
			this.key = key;
			this.tag = tag;
			this.id = id;
		}
	}
}
