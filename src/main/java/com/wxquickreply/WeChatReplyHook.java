package com.wxquickreply;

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
import android.text.TextUtils;
import android.util.Log;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
	/** WeChat 8.0.80/3220 wrapper around the RemoteInput results bundle. */
	private static final String WECHAT_RESULT_HELPER = "z2.s1";

	/** WeChat obfuscates the car-mode gate holder between releases; a profile is used only if every method matches. */
	private static final String[][] GATE_PROFILES = {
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
	/** Last posted chat notification, re-posted after a reply so SystemUI stops its spinner. */
	private static volatile String sReplyTag;
	private static volatile int sReplyId = Integer.MIN_VALUE;
	private static volatile Notification sReplyNotification;
	private static volatile ConversationState sReplyState;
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

	private WeChatReplyHook() {}

	static void install(final XposedModule module, final ClassLoader loader) {
		sLoader = loader;
		hookApplicationCreate(module);
		hookPendingIntentBuilders(module);
		hookNotify(module);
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
		try {
			final Class<?> helper = Class.forName(WECHAT_RESULT_HELPER, false, loader);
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
		} catch (final Throwable failure) {
			module.log(Log.WARN, TAG, "hook result helper failed", failure);
		}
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
			// Fallback: synthesise the reply with the talker read from the notification's content intent.
			final String talker = resolveTalker(notification);
			if (talker == null) return null;
			final RemoteInput input = new RemoteInput.Builder(WECHAT_REPLY_RESULT_KEY)
					.setAllowFreeFormInput(true).setLabel(REPLY_LABEL).build();
			reply = new Action.Builder(null, REPLY_LABEL, proxyReply(context, id, null, talker, WECHAT_REPLY_RESULT_KEY))
					.addRemoteInput(input).setAllowGeneratedReplies(true).build();
		}

		sReplyTag = tag;
		sReplyId = id;
		sReplyState = null;

		// WeChat only shows the newest message; rebuild the notification as a conversation transcript.
		final boolean chat = nativeReply != null || isChatTicker(notification.tickerText);
		final ConversationState state = chat ? updateConversation(tag, id, notification) : null;
		final Notification decorated = state == null ? null : renderConversation(context, state, notification);
		final Notification target = decorated != null ? decorated : notification;
		target.actions = mergeReplyAction(target.actions, reply);
		sReplyNotification = target;
		sReplyState = state;
		return target;
	}

	/** Adds the newest incoming message to the transcript kept for this notification. */
	private static ConversationState updateConversation(final String tag, final int id, final Notification source) {
		final String key = (tag == null ? "" : tag) + '#' + id;
		final String talker = resolveTalker(source);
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
	private static void acknowledgeReply(final Context context, final CharSequence reply) {
		final Notification notification = sReplyNotification;
		final int id = sReplyId;
		if (notification == null || id == Integer.MIN_VALUE) return;
		try {
			Notification updated = null;
			final ConversationState state = sReplyState;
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
			final NotificationManager manager =
					(NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
			if (manager == null) return;
			manager.notify(sReplyTag, id, updated);
			sReplyNotification = updated;
		} catch (final Throwable failure) {
			Log.w(TAG, "reply acknowledge failed", failure);
		}
	}

	private static String resolveTalker(final Notification notification) {
		Intent source = null;
		final PendingIntent content = notification.contentIntent;
		if (content != null) {
			synchronized (sIntentByTarget) {
				source = sIntentByTarget.get(content);
			}
		}
		if (source == null) {
			synchronized (sIntentByTarget) {
				for (final Intent candidate : sIntentByTarget.values())
					if (isChatIntent(candidate)) source = candidate;
			}
		}
		if (source == null) return null;
		return extractTalker(source.getExtras());
	}

	private static String extractTalker(final Bundle extras) {
		if (extras == null) return null;
		for (final String key : TALKER_KEYS) {
			final CharSequence value = readString(extras, key);
			if (value != null && value.length() > 0) return value.toString();
		}
		for (final String key : extras.keySet()) {
			if (key == null) continue;
			final String lower = key.toLowerCase(Locale.ROOT);
			if (!lower.contains("user") && !lower.contains("talker")) continue;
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

	private static boolean isChatIntent(final Intent intent) {
		final Bundle extras = intent.getExtras();
		if (extras != null) for (final String key : extras.keySet()) {
			if (key == null) continue;
			final String lower = key.toLowerCase(Locale.ROOT);
			if (lower.contains("user") || lower.contains("talker") || lower.contains("chat")) return true;
		}
		return intent.getComponent() != null
				&& intent.getComponent().getClassName().contains("Chatting");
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
				final Bundle results = RemoteInput.getResultsFromIntent(intent);
				final String resultKey = intent.getStringExtra(EXTRA_RESULT_KEY);
				if (results == null || resultKey == null) {
					// A submitted reply always needs the owning card re-posted, or its spinner never stops.
					acknowledgeReply(ctx, null);
					return;
				}
				final CharSequence text = results.getCharSequence(resultKey);
				if (text == null || text.length() == 0) return;

				final String talker = intent.getStringExtra(EXTRA_TALKER);
				if (talker != null) {
					acknowledgeReply(ctx, dispatchSyntheticReply(ctx, talker, text) ? text : null);
					return;
				}
				final PendingIntent target = intent.getParcelableExtra(EXTRA_TARGET, PendingIntent.class);
				if (target == null) {
					acknowledgeReply(ctx, null);
					return;
				}
				final Intent fill = new Intent()
						.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
						.setPackage(target.getCreatorPackage());
				RemoteInput.addResultsToIntent(new RemoteInput[]{new RemoteInput.Builder(resultKey).build()},
						fill, results);
				try {
					target.send(ctx, 0, fill);
					acknowledgeReply(ctx, text);
				} catch (final PendingIntent.CanceledException failure) {
					Log.w(TAG, "native reply dispatch failed", failure);
					acknowledgeReply(ctx, null);
				}
			}
		};
		final IntentFilter filter = new IntentFilter(ACTION_PROXY_REPLY);
		filter.addDataScheme("id");
		context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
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

	/** The reply send path needs MMKernel; a headless process may never have initialised it. */
	private static boolean ensureKernelInitialized(final Context context) {
		try {
			final Class<?> kernel = Class.forName("zp0.j1", false, loader());
			final java.lang.reflect.Field instanceField = kernel.getField("m");
			if (instanceField.get(null) != null) return true;
			final Application application = (Application) context.getApplicationContext();
			Object profile;
			try {
				profile = Class.forName("com.tencent.mm.legacy.app.WeChatSplash", false, loader())
						.getMethod("profile").invoke(null);
			} catch (final Throwable failure) {
				profile = null;
			}
			if (profile == null) {
				// The splash class holds the profile only in its own class loader; rebuild the same descriptor.
				final Class<?> profileClass = Class.forName("dq0.c", false, loader());
				for (final java.lang.reflect.Constructor<?> constructor : profileClass.getDeclaredConstructors()) {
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
						profile = constructor.newInstance(args);
						break;
					} catch (final Throwable failure) {
						Log.w(TAG, "profile constructor " + constructor + " failed", failure);
					}
				}
			}
			if (profile == null) {
				Log.w(TAG, "MMKernel init skipped: no process profile");
				return false;
			}
			kernel.getMethod("h", Class.forName("dq0.c", false, loader())).invoke(null, profile);
			return instanceField.get(null) != null;
		} catch (final Throwable failure) {
			Log.w(TAG, "MMKernel init failed", failure);
			return false;
		}
	}

	/**
	 * WeChat's reply receiver resolves its send service through the feature-service manager (fi5.n0), which this
	 * process may never have initialised. Set it up the same way WeChat's own application bootstrap does.
	 */
	private static boolean ensureServiceManagerInitialized(final Context context) {
		try {
			final Class<?> manager = Class.forName("fi5.n0", false, loader());
			final java.lang.reflect.Field readyField = manager.getDeclaredField("f");
			readyField.setAccessible(true);
			final boolean[] ready = (boolean[]) readyField.get(null);
			if (ready != null && ready.length > 0 && ready[0]) return true;

			final Application application = (Application) context.getApplicationContext();
			final Class<?> registry = Class.forName("us.g", false, loader());
			final java.lang.reflect.Field applicationField = registry.getField("c");
			if (applicationField.get(null) == null) applicationField.set(null, application);
			final Object[] services = (Object[]) registry.getField("a").get(null);
			if (services != null && services.length > 0 && services[0] == null) {
				services[0] = Class.forName("us.n2", false, loader()).getField("e").get(null);
			}
			final java.lang.reflect.Field holderField = registry.getField("b");
			Object holder = holderField.get(null);
			if (holder == null) {
				holder = Class.forName("com.tencent.mm.app.l0", false, loader()).getField("d").get(null);
				holderField.set(null, holder);
			}

			final Class<?> yClass = Class.forName("fi5.y", false, loader());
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

			final Class<?> holderClass = Class.forName("hi5.a", false, loader());
			final Method initialize = manager.getDeclaredMethod("d", Application.class, yClass, holderClass);
			initialize.invoke(null, application, provider, holder);
			final boolean[] after = (boolean[]) readyField.get(null);
			return after != null && after.length > 0 && after[0];
		} catch (final Throwable failure) {
			Log.w(TAG, "service manager init failed", failure);
			return false;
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
