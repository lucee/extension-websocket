package org.lucee.extension.websocket;

import java.io.IOException;
import java.util.Date;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.lucee.extension.websocket.client.WSClient;
import org.lucee.extension.websocket.client.WSClients;
import org.lucee.extension.websocket.util.AsyncInvoker;
import org.lucee.extension.websocket.util.GraceStop;
import org.lucee.extension.websocket.util.SessionMonitor;
import org.lucee.extension.websocket.util.WSUtil;

import lucee.loader.engine.CFMLEngine;
import lucee.loader.engine.CFMLEngineFactory;
import lucee.runtime.Component;
import lucee.runtime.Mapping;
import lucee.runtime.PageContext;
import lucee.runtime.PageSource;
import lucee.runtime.component.Property;
import lucee.runtime.config.Config;
import lucee.runtime.config.ConfigWeb;
import lucee.runtime.exp.PageException;
import lucee.runtime.type.Collection;
import lucee.runtime.type.Struct;
import lucee.runtime.type.UDF;

public class BaseWebSocketEndpoint {
	private static final Collection.Key GRACE_PERIOD;
	private static final int DEFAULT_GRACE_PERIOD = 5;
	private final Date startTime;
	private final WebSocketEndpointFactory factory;
	private ConfigWeb cw;
	private final boolean delegatedRouter;
	private final Map<Object, BaseWebSocketEndpoint> delegatedSessions;
	private static AsyncInvoker firstOpen;
	private static AsyncInvoker lastClose;
	private AsyncInvoker openAsync;
	private int gracePeriodOpenAsync;
	private int gracePeriodFirstOpen;
	private StringBuilder messageBuffer;
	private static Object newerVersion;
	private long idleTimeout = -1;
	private int id;
	private static AtomicInteger counter = new AtomicInteger(1);
	private static final AtomicLong openSequence = new AtomicLong();
	// name of the listener component the current thread is executing a listener function for
	private static final ThreadLocal<String> currentComponent = new ThreadLocal<>();

	// stale socket detection, all in milliseconds, -1 means not resolved yet, 0 means disabled
	private long pingInterval = -1;
	private long pongTimeout = -1;
	private long staleTimeout = -1;

	public static Map<String, Instance> instances = new ConcurrentHashMap<>();

	static {
		GRACE_PERIOD = CFMLEngineFactory.getInstance().getCastUtil().toKey("graceperiod");
	}

	// called by the Servelt engine
	public BaseWebSocketEndpoint() {
		this(false);
	}

	// LDEV-7234: when injected as newerVersion into a pre-restart endpoint class, act as a stateless
	// per-session router so concurrent sessions across web contexts never share mutable endpoint state
	protected BaseWebSocketEndpoint(boolean delegatedRouter) {
		this.delegatedRouter = delegatedRouter;
		this.delegatedSessions = delegatedRouter ? new ConcurrentHashMap<>() : null;
		startTime = new Date();
		WebSocketEndpointFactory f = null;
		try {
			f = WebSocketEndpointFactory.getInstance();
		}
		catch (Exception ee) {
			Config config = CFMLEngineFactory.getInstance().getThreadConfig();
			WSUtil.error(config, ee);
		}
		factory = f;

		Config config = CFMLEngineFactory.getInstance().getThreadConfig();
		if (config != null && !(config instanceof ConfigWeb)) WSUtil.info(config, "init WebSocketEndpoint");
		id = counter.incrementAndGet();
	}

	public boolean isDelegatedRouter() {
		return delegatedRouter;
	}

	private BaseWebSocketEndpoint getDelegate(Object session, boolean create) {
		if (session == null) return null;
		return create ? delegatedSessions.computeIfAbsent(session, k -> new BaseWebSocketEndpoint()) : delegatedSessions.get(session);
	}

	private ConfigWeb resolveConfig(Object session, String componentName) {
		if (this.cw != null) return this.cw;
		try {
			this.cw = WSUtil.getConfig(factory.getConfigServer(), session);
			return this.cw;
		}
		catch (RuntimeException e) {
			WSUtil.error(factory.getConfigServer(), "failed to resolve web context for websocket component [" + componentName + "]", e);
			throw e;
		}
	}

	public static void inject(Object nv) {
		// guard against self-delegation which causes infinite recursion
		if (nv instanceof BaseWebSocketEndpoint) return;
		newerVersion = nv;
	}

	private static Object on(ConfigWeb cw, String methodName, Object... args) throws PageException, IOException {
		WSUtil.warn(cw, "calling [" + methodName + "] via reflection, the websocket endpoint can only be registered once per servlet engine lifecycle, a servlet engine restart is required for direct calls");
		CFMLEngine eng = CFMLEngineFactory.getInstance();
		return eng.getClassUtil().callMethod(newerVersion, eng.getCreationUtil().createKey(methodName), args);
	}

	public void onOpen(Object session, Object endpointConfig, String componentName) throws PageException, IOException {

		// in case we have a newer version injected, we use that newver version
		if (newerVersion != null) {
			on(WSUtil.getConfig(factory.getConfigServer(), session), "onOpen", session, endpointConfig, componentName);
			return;
		}

		if (delegatedRouter) {
			BaseWebSocketEndpoint ep = new BaseWebSocketEndpoint();
			delegatedSessions.put(session, ep);
			ep.onOpen(session, endpointConfig, componentName);
			return;
		}

		resolveConfig(session, componentName);

		synchronized (factory) {
			factory.setSessions(cw, session);
			WSUtil.info(cw, "onOpen got involved for component [" + componentName + "], current session size [" + factory.getSessions(cw).size() + "], session size 1==first open");
			// onFirstOpen
			if (factory.getSessions(cw).size() == 1) {
				PageContext pc = WSUtil.createPageContext(factory, cw, session, componentName);
				setIdleTimeoutWhenNeeded(pc, componentName, session);
				try {
					UDF ofo = getStaticFunction(pc, session, componentName, factory.ON_FIRST_OPEN);
					if (ofo != null) {
						WSUtil.info(cw, "calling [onFirstOpen] function for component [" + componentName + "]");
						gracePeriodFirstOpen = CFMLEngineFactory.getInstance().getCastUtil().toIntValue(ofo.getMetaData(pc).get(GRACE_PERIOD, null), DEFAULT_GRACE_PERIOD);

						if (firstOpen == null || !firstOpen.isAlive()) {
							firstOpen = new AsyncInvoker(this, session, componentName, factory.ON_FIRST_OPEN, true, new Object[] { new WSClients(factory) });
							firstOpen.start();
						}
					}
					else {
						WSUtil.info(cw, "no [onFirstOpen] function found for component [" + componentName + "]");
					}
				}
				catch (PageException | IOException e) {
					WSUtil.error(cw, e);
					throw e;
				}
				finally {
					WSUtil.releasePageContext(pc);
				}
			}
		}

		// print.e("onOpen (" + session.getId() + "-" + startTime + "-" + factory.sessions.size() + "):" +
		// componentName);

		PageContext pc = WSUtil.createPageContext(factory, cw, session, componentName);
		setIdleTimeoutWhenNeeded(pc, componentName, session);
		try {
			// onOpenAsync
			UDF ooa = getFunction(pc, session, componentName, factory.ON_OPEN_ASYNC);
			if (ooa != null) {
				WSUtil.info(cw, "calling [onOpenAsync] function for component [" + componentName + "]");
				gracePeriodOpenAsync = CFMLEngineFactory.getInstance().getCastUtil().toIntValue(ooa.getMetaData(pc).get(GRACE_PERIOD, null), DEFAULT_GRACE_PERIOD);

				openAsync = new AsyncInvoker(this, session, componentName, factory.ON_OPEN_ASYNC, false, new Object[] { new WSClient(factory, session) });
				openAsync.start();
			}
			else {
				WSUtil.info(cw, "no [onOpenAsync] function found for component [" + componentName + "]");
			}
			// onOpen
			WSUtil.info(cw, "calling [onOpen] function for component [" + componentName + "]");
			Object res = invoke(pc, session, componentName, factory.ON_OPEN, new Object[] { new WSClient(factory, session) }, WSUtil.NULL);
			if (res == WSUtil.NULL) WSUtil.info(cw, "no [onOpen] function for component [" + componentName + "]");
			else WSUtil.info(cw, "called [onOpen] function for component [" + componentName + "]");
			WSUtil.send(cw, session, res);
		}
		catch (PageException | IOException e) {
			WSUtil.error(cw, e);
			throw e;
		}
		finally {
			WSUtil.releasePageContext(pc);
			if (pingInterval > 0 || staleTimeout > 0) SessionMonitor.ensureRunning();
		}
	}

	public String onMessage(Object session, String message, boolean last, String componentName) throws PageException, IOException {
		// in case we have a newer version injected, we use that newver version
		if (newerVersion != null) {
			return CFMLEngineFactory.getInstance().getCastUtil()
					.toString(on(WSUtil.getConfig(factory.getConfigServer(), session), "onMessage", session, message, last, componentName));
		}

		if (delegatedRouter) {
			return getDelegate(session, true).onMessage(session, message, last, componentName);
		}
		resolveConfig(session, componentName);

		WSUtil.info(cw, "onMessage got involved for component [" + componentName + "] with session id [" + WSUtil.getId(cw, session) + "]");
		Instance inst = instances.get(getId(session));
		if (inst != null) inst.lastMessage = System.currentTimeMillis();
		if (!last) {
			WSUtil.info(cw, "buffering message part for onMessage call involved for component [" + componentName + "] with session id [" + WSUtil.getId(cw, session)
					+ "], new part size: [" + message.length() + "], total buffered size: [" + (message.length() + (messageBuffer == null ? 0 : messageBuffer.length())) + "].");
			if (messageBuffer == null) messageBuffer = new StringBuilder();
			messageBuffer.append(message);
			return null;
		}
		else if (messageBuffer != null) {
			message = messageBuffer.append(message).toString();
			messageBuffer = new StringBuilder();
		}

		return onMessage(session, message, componentName);
	}

	private String onMessage(Object session, String message, String componentName) throws PageException, IOException {
		PageContext pc = WSUtil.createPageContext(factory, cw, session, componentName);
		setIdleTimeoutWhenNeeded(pc, componentName, session);
		try {
			WSUtil.info(cw,
					"calling [onMessage] for component [" + componentName + "] with session id [" + WSUtil.getId(cw, session) + "], message size: [" + message.length() + "].");

			Object res = WSUtil.isOpen(cw, session) ? invoke(pc, session, componentName, factory.ON_MESSAGE, new Object[] { new WSClient(factory, session), message }, WSUtil.NULL)
					: null;
			// session is closed
			if (!WSUtil.isOpen(cw, session)) {
				WSUtil.warn(cw, "session [" + WSUtil.getId(cw, session) + "], is no longer open.");
				return null;
			}
			// listener function did return null
			else if (res == null) {
				WSUtil.info(cw, "called [onMessage] for component [" + componentName + "] with session id [" + WSUtil.getId(cw, session) + "], message size: [" + message.length()
						+ "] with no return value provided.");
				return null;
			}
			// no listener function
			else if (res == WSUtil.NULL) {
				WSUtil.info(cw,
						"no [onMessage] for component [" + componentName + "] with session id [" + WSUtil.getId(cw, session) + "], message size: [" + message.length() + "].");
				return null;
			}
			WSUtil.info(cw, "called [onMessage] for component [" + componentName + "] with session id [" + WSUtil.getId(cw, session) + "], message size: [" + message.length()
					+ "], got a return value.");
			return CFMLEngineFactory.getInstance().getCastUtil().toString(res); // TODO could we use send from above instead?
		}
		catch (PageException | IOException e) {
			WSUtil.error(cw, e);
			throw e;
		}
		finally {
			WSUtil.releasePageContext(pc);
		}
	}

	/**
	 * called when the client answers a ping, pongs come from the browser network stack, so they also
	 * arrive for pages that are frozen (e.g. in Chrome's back/forward cache)
	 */
	public void onPong(Object session) {
		if (newerVersion != null) {
			try {
				on(WSUtil.getConfig(factory.getConfigServer(), session), "onPong", session);
			}
			catch (Exception e) {
			}
			return;
		}
		if (delegatedRouter) {
			BaseWebSocketEndpoint ep = getDelegate(session, false);
			if (ep != null) ep.onPong(session);
			return;
		}
		Instance inst = instances.get(getId(session));
		if (inst != null) inst.lastPong = System.currentTimeMillis();
	}

	public void onError(Object session, Throwable t, String componentName) throws PageException, IOException {
		// in case we have a newer version injected, we use that newver version
		if (newerVersion != null) {
			on(WSUtil.getConfig(factory.getConfigServer(), session), "onError", session, t, componentName);
			return;
		}

		if (delegatedRouter) {
			getDelegate(session, true).onError(session, t, componentName);
			return;
		}
		try {
			resolveConfig(session, componentName);
		}
		catch (RuntimeException e) {
			WSUtil.error(factory.getConfigServer(), "onError for component [" + componentName + "] without resolved web context", t);
			return;
		}

		WSUtil.info(cw, "onError got involved for component [" + componentName + "] with session id [" + WSUtil.getId(cw, session) + "]", t);

		PageContext pc = WSUtil.createPageContext(factory, cw, session, componentName);
		setIdleTimeoutWhenNeeded(pc, componentName, session);
		Struct cb = WSUtil.toCatchBlock(pc.getConfig(), t);
		try {
			if (WSUtil.isOpen(cw, session)) {
				WSUtil.info(cw, "calling [onError] for component [" + componentName + "] with session id [" + WSUtil.getId(cw, session) + "].");
				Object res = invoke(pc, session, componentName, factory.ON_ERROR, new Object[] { new WSClient(factory, session), cb }, WSUtil.NULL);
				if (WSUtil.isOpen(cw, session)) { // could be that the session was closed in invoke above
					if (res != WSUtil.NULL) {
						WSUtil.info(cw, "called [onError] for component [" + componentName + "] with session id [" + WSUtil.getId(cw, session) + "].");
						WSUtil.send(cw, session, res);
					}
					else {
						WSUtil.info(cw, "no [onError] for component [" + componentName + "] with session id [" + WSUtil.getId(cw, session) + "].");
						WSUtil.send(cw, session, WSUtil.serializeJSON(pc, cb, false));
					}
				}
			}
		}
		catch (Exception e) {
			WSUtil.error(cw, e);
			Struct ncb = WSUtil.toCatchBlock(pc.getConfig(), e);
			ncb.setEL("origin", cb);
			WSUtil.send(cw, session, WSUtil.serializeJSON(pc, ncb, false));
		}
		finally {
			WSUtil.releasePageContext(pc);
		}

	}

	public void onClose(Object session, Object closeReason, String componentName) throws PageException, IOException {
		try {
			// in case we have a newer version injected, we use that newver version
			if (newerVersion != null) {
				on(WSUtil.getConfig(factory.getConfigServer(), session), "onClose", session, closeReason, componentName);
				return;
			}

			if (delegatedRouter) {
				BaseWebSocketEndpoint ep = delegatedSessions.remove(session);
				if (ep != null) ep.onClose(session, closeReason, componentName);
				return;
			}
			resolveConfig(session, componentName);

			WSUtil.info(cw,
					"onClose got involved for component [" + componentName + "], current session size [" + factory.getSessions(cw).size() + "], session size 0==last close");
			{
				PageContext pc = WSUtil.createPageContext(factory, cw, session, componentName);
				setIdleTimeoutWhenNeeded(pc, componentName, session);
				try {
					WSUtil.info(cw, "calling [onClose] for component [" + componentName + "] with session id [" + WSUtil.getId(cw, session) + "].");
					Object res = invoke(pc, session, componentName, factory.ON_CLOSE,
							new Object[] { new WSClient(factory, session), WSUtil.getReasonPhrase(cw, session, closeReason) }, WSUtil.NULL);

					if (res != WSUtil.NULL) {
						WSUtil.info(cw, "called [onClose] for component [" + componentName + "] with session id [" + WSUtil.getId(cw, session) + "].");
					}
					else {
						WSUtil.info(cw, "no [onClose] for component [" + componentName + "] with session id [" + WSUtil.getId(cw, session) + "].");
					}
				}
				catch (PageException | IOException e) {
					WSUtil.error(cw, e);
					throw e;
				}
				finally {
					WSUtil.releasePageContext(pc);
				}
			}
			// close openAsync
			if (this.openAsync != null && openAsync.isAlive()) {
				new GraceStop(openAsync, gracePeriodOpenAsync).start();
			}

			// onLastClose
			synchronized (factory) {
				factory.remSessions(cw, session);
				// factory.sessions.remove(session.getId());

				// onLastClose
				if (factory.getSessions(cw).size() == 0) {
					WSUtil.info(cw, "calling [onLastClose] function for component [" + componentName + "]");
					PageContext pc = WSUtil.createPageContext(factory, cw, session, componentName);
					try {
						UDF olc = getStaticFunction(pc, session, componentName, factory.ON_LAST_CLOSE);
						if (olc != null) {
							lastClose = new AsyncInvoker(this, session, componentName, factory.ON_LAST_CLOSE, true, new Object[] {});
							lastClose.start();
							WSUtil.info(cw, "async triggered [onLastClose] for component [" + componentName + "].");
						}
						else {
							WSUtil.info(cw, "no STATIC function [onLastClose] for component [" + componentName + "].");
						}
					}
					catch (PageException | IOException e) {
						WSUtil.error(cw, e);
						throw e;
					}
					finally {
						WSUtil.releasePageContext(pc);
					}

					// close onFirstOpen
					if (firstOpen != null && firstOpen.isAlive()) {
						new GraceStop(firstOpen, gracePeriodFirstOpen).start();
					}
				}
			}
		}
		finally {
			synchronized (session) {
				instances.remove(getId(session));
			}
		}
	}

	private void setIdleTimeoutWhenNeeded(PageContext pc, String componentName, Object session) throws PageException, IOException {
		if (idleTimeout == -1) {
			synchronized (startTime) {
				if (idleTimeout == -1) {
					long ping = -1, pong = -1, stale = -1;
					// read idle timeout and stale detection settings from the listener properties if they exist
					try {
						Component c = getCFC(pc, session, componentName);
						for (Property p: c.getProperties(false, true, false, false)) {
							if ("idleTimeout".equalsIgnoreCase(p.getName())) {
								idleTimeout = toMillis(p.getValue());
							}
							else if ("pingInterval".equalsIgnoreCase(p.getName())) {
								ping = toMillis(p.getValue());
							}
							else if ("pongTimeout".equalsIgnoreCase(p.getName())) {
								pong = toMillis(p.getValue());
							}
							else if ("staleTimeout".equalsIgnoreCase(p.getName())) {
								stale = toMillis(p.getValue());
							}
						}
					}
					catch (Exception e) {
						WSUtil.error(cw, e);
					}

					pingInterval = ping >= 0 ? ping : factory.getPingInterval(pc.getConfig());
					pongTimeout = pong >= 0 ? pong : factory.getPongTimeout(pc.getConfig());
					staleTimeout = stale >= 0 ? stale : factory.getStaleTimeout(pc.getConfig());

					if (idleTimeout < 1) idleTimeout = factory.getIdleTimeout(pc.getConfig());
					WSUtil.setMaxIdleTimeout(cw, session, idleTimeout);
				}
			}
		}
	}

	// seconds (as defined in the listener) to milliseconds, -1 if not set or invalid
	private static long toMillis(Object value) {
		long l = CFMLEngineFactory.getInstance().getCastUtil().toLongValue(value, -1);
		return l > 0 ? l * 1000 : l;
	}

	public long getPingInterval() {
		return pingInterval;
	}

	public long getPongTimeout() {
		return pongTimeout;
	}

	public long getStaleTimeout() {
		return staleTimeout;
	}

	/**
	 * name of the listener component the current thread is executing a listener function for, null when
	 * called outside a listener function (e.g. from a regular request)
	 */
	public static String getCurrentComponent() {
		return currentComponent.get();
	}

	private Component getCFC(PageContext pc, Object session, String componentName) throws PageException, IOException {
		String id = getId(session);
		Instance inst = instances.get(id);
		if (inst == null) {
			synchronized (session) {
				inst = instances.get(id);
				if (inst == null) {
					Mapping mapping = factory.getComponentMapping(pc);
					PageSource ps = mapping.getPageSource(componentName + ".cfc");
					Component cfc = WSUtil.loadComponent(pc, ps, "/" + componentName + ".cfc", false, false, true);
					instances.put(id, inst = new Instance(this, session, cfc, componentName, cw == null ? null : WSUtil.getContextId(cw)));
				}
			}
		}
		return inst.cfc;
	}

	// id is per key, per endpoint
	private String getId(Object session) {
		return id + ":" + WSUtil.getId(cw, session);
	}

	private UDF getFunction(PageContext pc, Object session, String componentName, Collection.Key udfName) throws PageException, IOException {
		Object obj = getCFC(pc, session, componentName).get(udfName, null);
		if (obj instanceof UDF) return (UDF) obj;
		return null;

	}

	private UDF getStaticFunction(PageContext pc, Object session, String componentName, Collection.Key udfName) throws PageException, IOException {
		Object obj = getCFC(pc, session, componentName).staticScope().get(udfName, null);
		if (obj instanceof UDF) return (UDF) obj;
		return null;
	}

	public Object invoke(PageContext pc, Object session, String componentName, Collection.Key udfName, Object[] args, Object rtnIfNoUDF) throws PageException, IOException {
		Component cfc = getCFC(pc, session, componentName);
		// has function
		if (cfc.get(udfName, null) instanceof UDF) {
			String prev = currentComponent.get();
			currentComponent.set(componentName);
			try {
				return cfc.call(pc, udfName, args);
			}
			finally {
				if (prev == null) currentComponent.remove();
				else currentComponent.set(prev);
			}
		}
		return rtnIfNoUDF;
	}

	public Object invokeStatic(PageContext pc, Object session, String componentName, Collection.Key udfName, Object[] args, Object rtnIfNoUDF) throws PageException, IOException {
		Component cfc = getCFC(pc, session, componentName);
		// has function
		if (cfc.staticScope().get(udfName, null) instanceof UDF) {
			String prev = currentComponent.get();
			currentComponent.set(componentName);
			try {
				return cfc.staticScope().call(pc, udfName, args);
			}
			finally {
				if (prev == null) currentComponent.remove();
				else currentComponent.set(prev);
			}
		}
		return rtnIfNoUDF;
	}

	public ConfigWeb getConfig() {
		return cw;
	}

	public WebSocketEndpointFactory getFactory() {
		return factory;
	}

	public static class Instance {

		public final Object session;
		public final Component cfc;
		public final BaseWebSocketEndpoint endpoint;
		public final String componentName;
		public final String contextId;
		public final long openTime;
		public final long sequence;
		public volatile long lastMessage;
		public volatile long lastPing;
		public volatile long lastPong;

		public Instance(Object session, Component cfc) {
			this(null, session, cfc, null, null);
		}

		public Instance(BaseWebSocketEndpoint endpoint, Object session, Component cfc, String componentName, String contextId) {
			this.endpoint = endpoint;
			this.session = session;
			this.cfc = cfc;
			this.componentName = componentName;
			this.contextId = contextId;
			this.openTime = System.currentTimeMillis();
			this.sequence = openSequence.incrementAndGet();
			this.lastMessage = openTime;
		}

	}
}
