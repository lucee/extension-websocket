package org.lucee.extension.websocket.util;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.security.Principal;
import java.util.Collections;
import java.util.List;
import java.util.WeakHashMap;
import java.util.Map;
import java.util.Map.Entry;

import org.lucee.extension.websocket.WebSocketEndpointFactory;

import lucee.commons.io.log.Log;
import lucee.commons.io.res.Resource;
import lucee.loader.engine.CFMLEngine;
import lucee.loader.engine.CFMLEngineFactory;
import lucee.loader.util.Util;
import lucee.runtime.Component;
import lucee.runtime.Mapping;
import lucee.runtime.PageContext;
import lucee.runtime.PageSource;
import lucee.runtime.config.Config;
import lucee.runtime.config.ConfigServer;
import lucee.runtime.config.ConfigWeb;
import lucee.runtime.exp.PageException;
import lucee.runtime.ext.function.BIF;
import lucee.runtime.type.Struct;
import lucee.runtime.util.Cast;
import lucee.runtime.util.ClassUtil;
import lucee.runtime.util.Decision;

public class WSUtil {
	private static final boolean LOG2CONSOLE = false;
	public static final short TYPE_UNDEFINED = 0;
	public static final short TYPE_JAKARTA = 1;
	public static final short TYPE_JAVAX = 2;
	public static final short TYPE_NOT_AVAILABLE = -1;

	public static final String SERIALIZE_JSON_CLASS = "lucee.runtime.functions.conversion.SerializeJSON";
	public static final String SERIALIZE_CLASS = "lucee.runtime.functions.dynamicEvaluation.Serialize";
	public static final String EVALUATE_CLASS = "lucee.runtime.functions.dynamicEvaluation.Evaluate";
	public static final String DESERIALIZE_JSON_CLASS = "lucee.runtime.functions.conversion.DeserializeJSON";

	public static final Object NULL = new Object();
	public static final String DEFAULT_DIRECTORY = "{lucee-config}/websockets/";
	private static short containerType;

	public static String getSystemPropOrEnvVar(String name, String defaultValue) {
		// env
		String value = System.getenv(name);
		if (!Util.isEmpty(value)) return value;

		// prop
		value = System.getProperty(name);
		if (!Util.isEmpty(value)) return value;

		// env 2
		name = name.replace('.', '_').toUpperCase();
		value = System.getenv(name);
		if (!Util.isEmpty(value)) return value;

		return defaultValue;
	}

	public static Component loadComponent(PageContext pc, PageSource ps, String callPath, boolean isRealPath, boolean silent, boolean executeConstr) throws PageException {
		try {
			CFMLEngine eng = CFMLEngineFactory.getInstance();
			Class<?> clazz = eng.getClassUtil().loadClass("lucee.runtime.component.ComponentLoader");
			return (Component) eng.getClassUtil().callStaticMethod(clazz, "loadComponent",
					new Object[] { pc, ps, callPath, isRealPath, silent, executeConstr });
		}
		catch (Exception e) {
			throw CFMLEngineFactory.getInstance().getCastUtil().toPageException(e);
		}
	}

	public static Mapping getMapping(ConfigWeb cw, String path) {
		return CFMLEngineFactory.getInstance().getCreationUtil().createMapping(cw, "/ws", path, null, Config.INSPECT_ONCE, true, false, false, false, true, true, null, -1, -1);
	}

	// user property (per websocket session) holding the ServletContext of the webapp that accepted the handshake
	static final String SERVLET_CONTEXT_PROPERTY = "org.lucee.extension.websocket.servletContext";

	// sessions whose ServletContext was already taken out of the user properties (so it is not exposed to CFML)
	private static final Map<Object, Object> sessionServletContexts = Collections.synchronizedMap(new WeakHashMap<Object, Object>());

	/**
	 * Called from the endpoint configurator during the handshake. Tomcat passes a per-session endpoint config here and
	 * copies its user properties into the websocket session, so the ServletContext of the webapp that accepted the
	 * connection can later be read back from the session (see getSessionServletContext).
	 */
	static void rememberHandshakeServletContext(Object endpointConfig, Object handshakeRequest) {
		try {
			Object req = getFieldValue(handshakeRequest, "request"); // Tomcat WsHandshakeRequest, still set during modifyHandshake
			if (req == null) return;
			Object sc = callNoArg(req, "getServletContext");
			if (sc == null) return;
			Object props = callNoArg(endpointConfig, "getUserProperties");
			if (props instanceof Map) ((Map) props).put(SERVLET_CONTEXT_PROPERTY, sc);
		}
		catch (Throwable t) {
			// not Tomcat or unexpected internals: getConfig falls back to matching the context path
		}
	}

	/**
	 * ServletContext of the webapp (and host) that accepted this websocket connection, or null when it cannot be determined.
	 */
	static Object getSessionServletContext(Object session) {
		if (session == null) return null;
		Object cached = sessionServletContexts.get(session);
		if (cached != null) return cached;
		Object sc = null;
		try {
			Object props = callNoArg(session, "getUserProperties");
			if (props instanceof Map) {
				sc = ((Map) props).remove(SERVLET_CONTEXT_PROPERTY);
			}
		}
		catch (Throwable t) {
		}
		if (sc == null) {
			// fallback: Tomcat keeps the endpoint config of the session, its user properties hold the same value
			try {
				Object ec = getFieldValue(session, "endpointConfig");
				Object props = ec == null ? null : callNoArg(ec, "getUserProperties");
				if (props instanceof Map) sc = ((Map) props).get(SERVLET_CONTEXT_PROPERTY);
			}
			catch (Throwable t) {
			}
		}
		if (sc == null) {
			// fallback: the server container of a Tomcat session belongs to exactly one ServletContext
			try {
				Object container = getFieldValue(session, "webSocketContainer");
				if (container != null) sc = getFieldValue(container, "servletContext");
			}
			catch (Throwable t) {
			}
		}
		if (sc != null) sessionServletContexts.put(session, sc);
		return sc;
	}

	private static Object getFieldValue(Object obj, String name) throws Exception {
		if (obj == null) return null;
		for (Class<?> c = obj.getClass(); c != null; c = c.getSuperclass()) {
			try {
				Field f = c.getDeclaredField(name);
				f.setAccessible(true);
				return f.get(obj);
			}
			catch (NoSuchFieldException e) {
			}
		}
		return null;
	}

	private static Object callNoArg(Object obj, String method) throws Exception {
		Method m = obj.getClass().getMethod(method);
		m.setAccessible(true);
		return m.invoke(obj);
	}

	private static String getRealPath(Object sc) {
		if (sc == null) return null;
		try {
			String rp = (String) callGetRealPath(sc, "getRealPath");
			if (rp == null) return null;
			return CFMLEngineFactory.getInstance().getResourceUtil().prettifyPath(rp);
		}
		catch (Throwable t) {
			return null;
		}
	}

	private static Object callGetRealPath(Object obj, String method) throws Exception {
		Method m = obj.getClass().getMethod(method, String.class);
		return m.invoke(obj, "/");
	}

	/**
	 * Find the web context whose ServletContext is the one that accepted the websocket connection. Several hosts can each
	 * have a ROOT webapp, all with context path "", so the context path alone is not unique.
	 */
	private static ConfigWeb findConfigByServletContext(ConfigWeb[] webs, Object sessionSc) {
		if (sessionSc == null) return null;
		String sessionRealPath = null;
		ConfigWeb realPathMatch = null;
		for (ConfigWeb cw: webs) {
			if (cw == null) continue;
			Object sc;
			try {
				sc = getServletContext(cw);
			}
			catch (RuntimeException e) {
				continue;
			}
			if (sc == null) continue;
			if (sc == sessionSc) return cw;
			if (realPathMatch == null) {
				if (sessionRealPath == null) sessionRealPath = getRealPath(sessionSc);
				if (sessionRealPath != null && sessionRealPath.equals(getRealPath(sc))) realPathMatch = cw;
			}
		}
		return realPathMatch;
	}

	public static ConfigWeb getConfig(ConfigServer cs, Object session) {
		// TODO make it better

		String reqContextPath = null;

		ConfigWeb[] webs = cs.getConfigWebs();

		// single web context — no ambiguity, just use it
		if (webs.length == 1 && webs[0] != null) return webs[0];

		// prefer the web context of the webapp that accepted this connection (distinguishes ROOT webapps of different hosts)
		ConfigWeb byServletContext = findConfigByServletContext(webs, getSessionServletContext(session));
		if (byServletContext != null) return byServletContext;

		// get a matching servletContext
		for (ConfigWeb cw: webs) {
			if (reqContextPath == null) {
				String reqURI = "";
				if (WSUtil.getContainerType(cw) == WSUtil.TYPE_JAKARTA) reqURI = ((jakarta.websocket.Session) session).getRequestURI().toString();
				else if (WSUtil.getContainerType(cw) == WSUtil.TYPE_JAVAX) reqURI = ((javax.websocket.Session) session).getRequestURI().toString();
				reqContextPath = getRequestContextPath(reqURI);
			}
			if (getContextPath(cw).equals(reqContextPath)) return cw;
		}

		throw new RuntimeException("no web context found matching context path [" + reqContextPath + "], available contexts: " + webs.length
				+ ". If behind a reverse proxy, ensure the context path is preserved.");
	}

	/**
	 * Context path of a websocket handshake request URI, i.e. the part before the "/ws" endpoint segment.
	 * Session.getRequestURI() is normally a path ("/ws/Listener" or "/app/ws/Listener"), but behind a reverse
	 * proxy Tomcat can hand out an absolute URI ("wss://127.0.0.1:8443/ws/Listener"). Only the path is used,
	 * so the scheme and authority are never mistaken for a context path.
	 */
	static String getRequestContextPath(String reqURI) {
		if (reqURI == null) return "";
		String path = reqURI;
		int scheme = path.indexOf("://");
		if (scheme >= 0) {
			int slash = path.indexOf('/', scheme + 3);
			path = slash >= 0 ? path.substring(slash) : "/";
		}
		int q = path.indexOf('?');
		if (q >= 0) path = path.substring(0, q);
		int ws = indexOfWsSegment(path);
		return ws >= 0 ? path.substring(0, ws) : path;
	}

	// index of the "/ws" path segment ("/ws", "/ws/..."), -1 if there is none
	private static int indexOfWsSegment(String path) {
		int from = 0;
		while (true) {
			int i = path.indexOf("/ws", from);
			if (i < 0) return -1;
			int end = i + 3;
			if (end == path.length() || path.charAt(end) == '/') return i;
			from = i + 1;
		}
	}

	private static String getContextPath(ConfigWeb cw) {
		CFMLEngine eng = CFMLEngineFactory.getInstance();
		Object sc = getServletContext(cw);
		if (sc == null) return "";
		try {
			String contextPath = (String) eng.getClassUtil().callMethod(sc, eng.getCastUtil().toKey("getContextPath"), new Object[] {});
			if (contextPath != null && !contextPath.isEmpty()) return contextPath;
		}
		catch (PageException e) {
		}
		// Fallback: extract from getRealPath
		try {
			String tmp = (String) eng.getClassUtil().callMethod(sc, eng.getCastUtil().toKey("getRealPath"), new Object[] { "/" });
			if (tmp == null) return "";
			tmp = eng.getResourceUtil().prettifyPath(tmp);
			tmp = eng.getListUtil().last(tmp, "/", true);
			if ("ROOT".equals(tmp)) return "";
			return "/" + tmp;
		}
		catch (PageException e) {
			return "";
		}
	}

	public static Mapping createMapping(PageContext pc, String componentPath) throws PageException, IOException {

		String resolvedPath = WSUtil.replacePlaceholder(componentPath, pc.getConfig());
		WSUtil.info(pc.getConfig(), "component path is [" + componentPath + "] resolved [" + resolvedPath + "]");

		Resource res = CFMLEngineFactory.getInstance().getResourceUtil().toResourceNotExisting(pc, resolvedPath, true, true);
		res.mkdirs();
		return CFMLEngineFactory.getInstance().getCreationUtil().createMapping(pc.getConfig(), "/ws", resolvedPath, null, Config.INSPECT_ONCE, true, false, false, false, true,
				true, null, -1, -1);
	}

	/**
	 * 
	 * @param session
	 * @param res
	 * @return return false when it could not send a message because the message was null, otherwise
	 *         true
	 * @throws PageException
	 * @throws IOException
	 * @throws EncodeException
	 */
	public static boolean send(ConfigWeb cw, Object session, Object res) throws PageException {
		if (res == null || res == NULL) return false;
		CFMLEngine eng = CFMLEngineFactory.getInstance();
		Cast cast = eng.getCastUtil();
		Decision dec = eng.getDecisionUtil();
		if (session == null || !isOpen(cw, session)) throw eng.getExceptionUtil().createApplicationException("cannot send message, connection to client is closed.");
		try {

			if (dec.isBinary(res)) sendBinary(cw, session, ByteBuffer.wrap(cast.toBinary(res)));
			else if (dec.isSimpleValue(res)) sendText(cw, session, cast.toString(res));
			else sendObject(cw, session, res);
			return true;
		}
		catch (Exception e) {
			throw cast.toPageException(e);
		}
	}

	public static Object broadcast(ConfigWeb cw, WebSocketEndpointFactory factory, Object res) throws PageException {
		if (res == null || res == NULL) return false;
		CFMLEngine eng = CFMLEngineFactory.getInstance();
		Cast cast = eng.getCastUtil();
		Decision dec = eng.getDecisionUtil();

		try {
			if (dec.isBinary(res)) {
				ByteBuffer data = ByteBuffer.wrap(cast.toBinary(res));
				for (Object session: factory.getSessions(cw)) {
					if (isOpen(cw, session)) sendBinary(cw, session, data);// session.getBasicRemote().sendBinary(data);
				}
			}
			else if (dec.isSimpleValue(res)) {
				String data = cast.toString(res);
				for (Object session: factory.getSessions(cw)) {
					if (isOpen(cw, session)) sendText(cw, session, data);
				}
			}
			else {
				for (Object session: factory.getSessions(cw)) {
					if (isOpen(cw, session)) sendObject(cw, session, res);
				}
			}
		}
		catch (Exception e) {
			throw cast.toPageException(e);
		}

		return null;
	}

	public static Struct toCatchBlock(Config config, Throwable t) {
		return CFMLEngineFactory.getInstance().getCastUtil().toPageException(t).getCatchBlock(config);
	}

	public static String serializeJSON(PageContext pc, Object var, boolean serializeQueryByColumns) throws PageException {
		CFMLEngine engine = CFMLEngineFactory.getInstance();
		Cast caster = engine.getCastUtil();
		try {
			BIF bif = engine.getClassUtil().loadBIF(pc, SERIALIZE_JSON_CLASS);
			return caster.toString(bif.invoke(pc, new Object[] { var, serializeQueryByColumns }));
		}
		catch (Exception e) {
			throw caster.toPageException(e);
		}
	}

	public static Object deserializeJSON(PageContext pc, String obj) throws PageException {
		CFMLEngine engine = CFMLEngineFactory.getInstance();
		Cast caster = engine.getCastUtil();
		try {
			BIF bif = engine.getClassUtil().loadBIF(pc, DESERIALIZE_JSON_CLASS);
			return bif.invoke(pc, new Object[] { obj });
		}
		catch (Exception e) {
			throw caster.toPageException(e);
		}
	}

	public static Object[] readConfig(PageContext pc) throws PageException, IOException {
		CFMLEngine eng = CFMLEngineFactory.getInstance();
		Charset utf8 = eng.getCastUtil().toCharset("UTF-8");
		String strConfigFile = WSUtil.getSystemPropOrEnvVar("lucee.websocket.config", null);

		Resource res;
		if (!eng.getStringUtil().isEmpty(strConfigFile, true)) {
			strConfigFile = WSUtil.replacePlaceholder(strConfigFile.trim(), pc.getConfig());
			res = eng.getResourceUtil().toResourceExisting(pc, strConfigFile);
			info(pc.getConfig(), "found system property/enviroment variable [lucee.websocket.config/LUCEE_WEBSOCKET_CONFIG] with value [" + strConfigFile + "]");
		}
		else {
			res = pc.getConfig().getConfigDir().getRealResource("websocket.json");

		}

		createConfigFileIfMissing(pc.getConfig(), res, utf8);

		info(pc.getConfig(), "found configuration at  [" + res + "]");

		String content = eng.getIOUtil().toString(res, utf8);

		return new Object[] { res, eng.getCastUtil().toStruct(deserializeJSON(pc, content)) };
	}

	// LDEV-6972: serialise the creation within this bundle, so concurrent callers (multiple Registrar threads) do not race
	private static final Object CONFIG_FILE_LOCK = new Object();

	public static void createConfigFileIfMissing(Config config, Resource res, Charset charset) throws IOException {
		if (res.isFile()) return;
		synchronized (CONFIG_FILE_LOCK) {
			if (res.isFile()) return;
			info(config, "creating configuration file at  [" + res + "], using default settings");
			res.getParentResource().mkdirs();
			try {
				CFMLEngineFactory.getInstance().getIOUtil().write(res, "{\n\t\"directory\":\"" + DEFAULT_DIRECTORY + "\", \n\t\"requestTimeout\":50, \n\t\"idleTimeout\":300\n}", false,
						charset);
			}
			catch (IOException e) {
				// an other process/bundle version may have created the file concurrently, that's fine
				if (!res.isFile() || res.length() == 0) throw e;
			}
		}
	}

	public static Object toCloseReason(ConfigWeb cw, Object obj) throws PageException {
		CFMLEngine eng = CFMLEngineFactory.getInstance();
		Cast cast = eng.getCastUtil();

		if (obj instanceof jakarta.websocket.CloseReason) return obj;
		if (obj instanceof javax.websocket.CloseReason) return obj;

		short ct = WSUtil.getContainerType(cw);
		boolean jak = ct == WSUtil.TYPE_JAKARTA;

		// Close Reason as a Struct
		Struct sct = cast.toStruct(obj, null);
		if (sct != null) {
			Object o = sct.get(cast.toKey("reason"), null);
			if (o == null) o = sct.get(cast.toKey("closereason"), null);
			if (o == null) o = sct.get(cast.toKey("close_reason"), null);
			if (o == null) o = sct.get(cast.toKey("message"), null);
			if (o == null) o = sct.get(cast.toKey("text"), null);

			if (o == null) throw eng.getExceptionUtil().createApplicationException("missing key [message] in struct for close reason");
			if (jak) return new jakarta.websocket.CloseReason((jakarta.websocket.CloseReason.CloseCode) toCloseCode(cw, sct), cast.toString(o));
			return new javax.websocket.CloseReason((javax.websocket.CloseReason.CloseCode) toCloseCode(cw, sct), cast.toString(o));
		}

		// Close Reason as String
		String str = cast.toString(obj, null);
		if (str != null) {
			if (jak) return new jakarta.websocket.CloseReason(jakarta.websocket.CloseReason.CloseCodes.NORMAL_CLOSURE, str);
			return new javax.websocket.CloseReason(javax.websocket.CloseReason.CloseCodes.NORMAL_CLOSURE, str);
		}

		throw eng.getExceptionUtil().createApplicationException(
				"object argument for close must be a string with a close reason message or a struct looking like this [ {message:'close for my own reason',code:'NORMAL_CLOSURE'} ]. The code is optional and by default it is [NORMAL_CLOSURE].");

	}

	private static Object toCloseCode(ConfigWeb cw, Struct sct) throws PageException {
		CFMLEngine eng = CFMLEngineFactory.getInstance();
		Cast cast = eng.getCastUtil();
		short ct = WSUtil.getContainerType(cw);
		boolean jak = ct == WSUtil.TYPE_JAKARTA;

		Object o = sct.get(cast.toKey("code"), null);
		if (o == null) o = sct.get(cast.toKey("closecode"), null);
		if (o == null) o = sct.get(cast.toKey("close_code"), null);
		if (o == null) return jak ? jakarta.websocket.CloseReason.CloseCodes.NORMAL_CLOSURE : javax.websocket.CloseReason.CloseCodes.NORMAL_CLOSURE;

		if (o instanceof jakarta.websocket.CloseReason.CloseCode) return o;
		if (o instanceof javax.websocket.CloseReason.CloseCode) return o;

		String str = cast.toString(o).toUpperCase();
		if ("CANNOT_ACCEPT".equals(str)) return jak ? jakarta.websocket.CloseReason.CloseCodes.CANNOT_ACCEPT : javax.websocket.CloseReason.CloseCodes.CANNOT_ACCEPT;
		if ("CLOSED_ABNORMALLY".equals(str)) return jak ? jakarta.websocket.CloseReason.CloseCodes.CLOSED_ABNORMALLY : javax.websocket.CloseReason.CloseCodes.CLOSED_ABNORMALLY;
		if ("GOING_AWAY".equals(str)) return jak ? jakarta.websocket.CloseReason.CloseCodes.GOING_AWAY : javax.websocket.CloseReason.CloseCodes.GOING_AWAY;
		if ("NO_EXTENSION".equals(str)) return jak ? jakarta.websocket.CloseReason.CloseCodes.NO_EXTENSION : javax.websocket.CloseReason.CloseCodes.NO_EXTENSION;
		if ("NO_STATUS_CODE".equals(str)) return jak ? jakarta.websocket.CloseReason.CloseCodes.NO_STATUS_CODE : javax.websocket.CloseReason.CloseCodes.NO_STATUS_CODE;
		if ("NORMAL_CLOSURE".equals(str)) return jak ? jakarta.websocket.CloseReason.CloseCodes.NORMAL_CLOSURE : javax.websocket.CloseReason.CloseCodes.NORMAL_CLOSURE;
		if ("NORMAL".equals(str)) return jak ? jakarta.websocket.CloseReason.CloseCodes.NORMAL_CLOSURE : javax.websocket.CloseReason.CloseCodes.NORMAL_CLOSURE;
		if ("NOT_CONSISTENT".equals(str)) return jak ? jakarta.websocket.CloseReason.CloseCodes.NOT_CONSISTENT : javax.websocket.CloseReason.CloseCodes.NOT_CONSISTENT;
		if ("PROTOCOL_ERROR".equals(str)) return jak ? jakarta.websocket.CloseReason.CloseCodes.PROTOCOL_ERROR : javax.websocket.CloseReason.CloseCodes.PROTOCOL_ERROR;
		if ("RESERVED".equals(str)) return jak ? jakarta.websocket.CloseReason.CloseCodes.RESERVED : javax.websocket.CloseReason.CloseCodes.RESERVED;
		if ("SERVICE_RESTART".equals(str)) return jak ? jakarta.websocket.CloseReason.CloseCodes.SERVICE_RESTART : javax.websocket.CloseReason.CloseCodes.SERVICE_RESTART;
		if ("TLS_HANDSHAKE_FAILURE".equals(str))
			return jak ? jakarta.websocket.CloseReason.CloseCodes.TLS_HANDSHAKE_FAILURE : javax.websocket.CloseReason.CloseCodes.TLS_HANDSHAKE_FAILURE;
		if ("TOO_BIG".equals(str)) return jak ? jakarta.websocket.CloseReason.CloseCodes.TOO_BIG : javax.websocket.CloseReason.CloseCodes.TOO_BIG;
		if ("TRY_AGAIN_LATER".equals(str)) return jak ? jakarta.websocket.CloseReason.CloseCodes.TRY_AGAIN_LATER : javax.websocket.CloseReason.CloseCodes.TRY_AGAIN_LATER;
		if ("UNEXPECTED_CONDITION".equals(str))
			return jak ? jakarta.websocket.CloseReason.CloseCodes.UNEXPECTED_CONDITION : javax.websocket.CloseReason.CloseCodes.UNEXPECTED_CONDITION;
		if ("VIOLATED_POLICY".equals(str)) return jak ? jakarta.websocket.CloseReason.CloseCodes.VIOLATED_POLICY : javax.websocket.CloseReason.CloseCodes.VIOLATED_POLICY;

		throw eng.getExceptionUtil().createApplicationException("Invalid closure code definition [" + str.toUpperCase()
				+ "], valid values are [CANNOT_ACCEPT,CLOSED_ABNORMALLY,GOING_AWAY,NO_EXTENSION,NO_STATUS_CODE,NORMAL_CLOSURE,NOT_CONSISTENT,PROTOCOL_ERROR,RESERVED,SERVICE_RESTART,TLS_HANDSHAKE_FAILURE,TOO_BIG,TRY_AGAIN_LATER,UNEXPECTED_CONDITION,VIOLATED_POLICY]");

	}

	public static String replacePlaceholder(String path, Config config) {
		if (path == null || path.indexOf('{') == -1) {
			return path;
		}
		// Handle {lucee-config} placeholder - this is the only one used by this extension
		if (path.startsWith("{lucee-config}")) {
			return config.getConfigDir().getAbsolutePath() + path.substring(14);
		}
		// Fallback: try loader's parsePlaceHolder for system placeholders ({temp-directory}, etc)
		return CFMLEngineFactory.getInstance().getResourceUtil().parsePlaceHolder(path);
	}

	public static PageContext createPageContext(WebSocketEndpointFactory factory, final ConfigWeb cw, final Object session, final String componentName) throws PageException {

		ByteArrayOutputStream baos = new ByteArrayOutputStream(); // TODO get nirvana Stream
		return createPageContext(cw, session, baos, Util.isEmpty(componentName) ? "/" : ("/" + componentName + ".cfc"), session == null ? "" : getQueryString(cw, session),
				factory.getRequestTimeout(cw));
	}

	private static PageContext createPageContext(final ConfigWeb cw, final Object session, OutputStream os, final String path, String qs, long timeout) throws PageException {
		try {
			CFMLEngine eng = CFMLEngineFactory.getInstance();
			ClassUtil classUtil = eng.getClassUtil();
			Class<?> clazz = classUtil.loadClass("lucee.runtime.thread.ThreadUtil");
			Object emptyCookies = getEmptyCookieArray(classUtil);
			return (PageContext) classUtil.callStaticMethod(clazz, "createPageContext",
					new Object[] { cw, os, "", path, qs, emptyCookies, null, null, null, null, true, timeout });
		}
		catch (Exception e) {
			throw CFMLEngineFactory.getInstance().getCastUtil().toPageException(e);
		}
	}

	private static Object getEmptyCookieArray(ClassUtil classUtil) throws Exception {
		try {
			// Try jakarta first (Lucee 7+)
			Class<?> cookieClass = classUtil.loadClass("jakarta.servlet.http.Cookie");
			return java.lang.reflect.Array.newInstance(cookieClass, 0);
		}
		catch (Exception e) {
			// Fall back to javax (Lucee 5/6)
			Class<?> cookieClass = classUtil.loadClass("javax.servlet.http.Cookie");
			return java.lang.reflect.Array.newInstance(cookieClass, 0);
		}
	}

	public static void releasePageContext(PageContext pc) {
		CFMLEngineFactory.getInstance().releasePageContext(pc, true);
	}

	public static void trace(Config config, String msg) {
		Log log = getLog(config);
		if (!LOG2CONSOLE && log != null) log.trace("websocket-endpoint-factory", msg);
		else console(msg);
	}

	public static void trace(Config config, String msg, Throwable t) {
		Log log = getLog(config);
		if (!LOG2CONSOLE && log != null) log.log(Log.LEVEL_TRACE, "websocket-endpoint-factory", msg, t);
		else console(msg, t);
	}

	public static void info(Config config, String msg) {
		Log log = getLog(config);
		if (!LOG2CONSOLE && log != null) log.info("websocket-endpoint-factory", msg);
		else console(msg);
	}

	public static void info(Config config, String msg, Throwable t) {
		Log log = getLog(config);
		if (!LOG2CONSOLE && log != null) log.log(Log.LEVEL_INFO, "websocket-endpoint-factory", msg, t);
		else console(msg, t);
	}

	public static void warn(Config config, String msg) {
		Log log = getLog(config);
		if (!LOG2CONSOLE && log != null) log.warn("websocket-endpoint-factory", msg);
		else console(msg);
	}

	public static void warn(Config config, String msg, Throwable t) {
		Log log = getLog(config);
		if (!LOG2CONSOLE && log != null) log.log(Log.LEVEL_WARN, "websocket-endpoint-factory", msg, t);
		else console(msg, t);
	}

	public static void error(Config config, Exception e) {
		Log log = getLog(config);
		if (!LOG2CONSOLE && log != null) log.error("websocket-endpoint-factory", e);
		else console(e);
	}

	public static void error(Config config, String msg, Throwable t) {
		Log log = getLog(config);
		if (!LOG2CONSOLE && log != null) log.log(Log.LEVEL_ERROR, "websocket-endpoint-factory", msg, t);
		else console(msg, t);
	}

	private static void console(String msg) {
		System.err.println(msg);
	}

	private static void console(String msg, Throwable t) {
		System.err.println(msg);
		t.printStackTrace();
	}

	private static void console(Throwable t) {
		t.printStackTrace();
	}

	public static Log getLog(Config config) {
		if (config == null) config = CFMLEngineFactory.getInstance().getThreadConfig();
		if (config instanceof ConfigServer) {
			// we only log to config Server if there is no web context
			Config cw = CFMLEngineFactory.getInstance().getThreadConfig();
			if (cw != null) config = cw;
		}
		if (config == null) return null;
		try {
			Log log = config.getLog("websocket");
			if (log == null) log = config.getLog("application");
			if (log != null) return log;
		}
		catch (Exception e) {
			Log log = config.getLog("application");
			log.error("websocket", e);
			return log;
		}
		return null;
	}

	public static String getLogName(ConfigWeb config) {
		try {
			config.getLog("websocket");
			return "websocket";
		}
		catch (Exception e) {
			return "application";
		}
	}

	public static boolean hasLogLevel(Config config, int level) {
		Log log = getLog(config);
		return log != null && log.getLogLevel() <= level;
	}

	public static String getId(ConfigWeb cw, Object session) {
		if (getContainerType(cw) == TYPE_JAKARTA) return ((jakarta.websocket.Session) session).getId();
		else if (getContainerType(cw) == TYPE_JAVAX) return ((javax.websocket.Session) session).getId();
		return null;
	}

	public static String getContextId(ConfigWeb cw) {
		lucee.runtime.config.Identification id = cw.getIdentification();
		return id == null ? null : id.getId();
	}

	public static boolean isOpen(ConfigWeb cw, Object session) {
		if (getContainerType(cw) == TYPE_JAKARTA) return ((jakarta.websocket.Session) session).isOpen();
		else if (getContainerType(cw) == TYPE_JAVAX) return ((javax.websocket.Session) session).isOpen();
		return false;
	}

	public static Object getBasicRemote(ConfigWeb cw, Object session) {
		if (getContainerType(cw) == TYPE_JAKARTA) return ((jakarta.websocket.Session) session).getBasicRemote();
		else if (getContainerType(cw) == TYPE_JAVAX) return ((javax.websocket.Session) session).getBasicRemote();
		return null;
	}

	public static void sendBinary(ConfigWeb cw, Object session, ByteBuffer data) throws IOException {
		synchronized (session) {
			Object br = getBasicRemote(cw, session);
			if (getContainerType(cw) == TYPE_JAKARTA) ((jakarta.websocket.RemoteEndpoint.Basic) br).sendBinary(data);
			else if (getContainerType(cw) == TYPE_JAVAX) ((javax.websocket.RemoteEndpoint.Basic) br).sendBinary(data);
		}
	}

	public static void sendText(ConfigWeb cw, Object session, String data) throws IOException {
		synchronized (session) {
			Object br = getBasicRemote(cw, session);
			if (getContainerType(cw) == TYPE_JAKARTA) ((jakarta.websocket.RemoteEndpoint.Basic) br).sendText(data);
			else if (getContainerType(cw) == TYPE_JAVAX) ((javax.websocket.RemoteEndpoint.Basic) br).sendText(data);
		}
	}

	public static void sendObject(ConfigWeb cw, Object session, Object data) throws Exception {
		synchronized (session) {
			Object br = getBasicRemote(cw, session);
			if (getContainerType(cw) == TYPE_JAKARTA) ((jakarta.websocket.RemoteEndpoint.Basic) br).sendObject(data);
			else if (getContainerType(cw) == TYPE_JAVAX) ((javax.websocket.RemoteEndpoint.Basic) br).sendObject(data);
		}
	}

	public static String getQueryString(ConfigWeb cw, Object session) {
		synchronized (session) {
			try {
				if (getContainerType(cw) == TYPE_JAKARTA) return ((jakarta.websocket.Session) session).getQueryString();
				else if (getContainerType(cw) == TYPE_JAVAX) return ((javax.websocket.Session) session).getQueryString();
			}
			catch (IllegalStateException ise) {
				// session already closed (e.g. the client went away before onOpenAsync started)
				return "";
			}
			return null;
		}
	}

	/**
	 * sends a websocket ping frame to the client, the client answers with a pong frame (handled by the
	 * container / browser network stack, not by page JavaScript)
	 */
	public static void sendPing(ConfigWeb cw, Object session, ByteBuffer payload) throws IOException {
		synchronized (session) {
			if (getContainerType(cw) == TYPE_JAKARTA) ((jakarta.websocket.Session) session).getBasicRemote().sendPing(payload);
			else if (getContainerType(cw) == TYPE_JAVAX) ((javax.websocket.Session) session).getBasicRemote().sendPing(payload);
		}
	}

	/**
	 * closes the session with close code 1001 (going away) and the given reason phrase
	 */
	public static void closeGoingAway(ConfigWeb cw, Object session, String reasonPhrase) throws IOException {
		if (getContainerType(cw) == TYPE_JAKARTA)
			close(cw, session, new jakarta.websocket.CloseReason(jakarta.websocket.CloseReason.CloseCodes.GOING_AWAY, reasonPhrase));
		else if (getContainerType(cw) == TYPE_JAVAX)
			close(cw, session, new javax.websocket.CloseReason(javax.websocket.CloseReason.CloseCodes.GOING_AWAY, reasonPhrase));
	}

	public static Object getReasonPhrase(ConfigWeb cw, Object session, Object closeReason) {
		synchronized (session) {
			if (getContainerType(cw) == TYPE_JAKARTA) return ((jakarta.websocket.CloseReason) closeReason).getReasonPhrase();
			else if (getContainerType(cw) == TYPE_JAVAX) return ((javax.websocket.CloseReason) closeReason).getReasonPhrase();
			return null;
		}
	}

	public static void close(ConfigWeb cw, Object session, Object cr) throws IOException {
		synchronized (session) {
			if (getContainerType(cw) == TYPE_JAKARTA) {
				if (cr != null) ((jakarta.websocket.Session) session).close((jakarta.websocket.CloseReason) cr);
				else((jakarta.websocket.Session) session).close();
			}
			else if (getContainerType(cw) == TYPE_JAVAX) {
				if (cr != null) ((javax.websocket.Session) session).close((javax.websocket.CloseReason) cr);
				else((javax.websocket.Session) session).close();
			}
		}
	}

	public static void setMaxIdleTimeout(ConfigWeb cw, Object session, long millis) {
		synchronized (session) {
			if (getContainerType(cw) == TYPE_JAKARTA) ((jakarta.websocket.Session) session).setMaxIdleTimeout(millis);
			else if (getContainerType(cw) == TYPE_JAVAX) ((javax.websocket.Session) session).setMaxIdleTimeout(millis);
		}
	}

	public static long getMaxIdleTimeout(ConfigWeb cw, Object session, long defaultValue) {
		synchronized (session) {
			if (getContainerType(cw) == TYPE_JAKARTA) return ((jakarta.websocket.Session) session).getMaxIdleTimeout();
			else if (getContainerType(cw) == TYPE_JAVAX) return ((javax.websocket.Session) session).getMaxIdleTimeout();
		}
		return defaultValue;
	}

	/**
	 * Get ServletContext from ConfigWeb using reflection to avoid javax/jakarta linking issues
	 */
	public static Object getServletContext(ConfigWeb cw) {
		try {
			CFMLEngine eng = CFMLEngineFactory.getInstance();
			return eng.getClassUtil().callMethod(cw, eng.getCastUtil().toKey("getServletContext"), new Object[] {});
		}
		catch (PageException e) {
			throw new RuntimeException("Failed to get ServletContext from ConfigWeb", e);
		}
	}

	/**
	 * Get real path from ServletContext using reflection
	 */
	public static String getServletContextRealPath(ConfigWeb cw, String path) {
		try {
			Object sc = getServletContext(cw);
			CFMLEngine eng = CFMLEngineFactory.getInstance();
			return (String) eng.getClassUtil().callMethod(sc, eng.getCastUtil().toKey("getRealPath"), new Object[] { path });
		}
		catch (PageException e) {
			throw new RuntimeException("Failed to get real path from ServletContext", e);
		}
	}

	/**
	 * Check if the ServletContext is a CLI implementation (should be skipped for websocket registration)
	 */
	public static boolean isCliServletContext(ConfigWeb cw) {
		Object sc = getServletContext(cw);
		if (sc == null) return true;
		ClassUtil util = CFMLEngineFactory.getInstance().getClassUtil();
		return util.isInstaneOf(sc.getClass(), "lucee.cli.servlet.ServletContextImpl");
	}

	/**
	 * Get attribute from ServletContext using reflection
	 */
	public static Object getServletContextAttribute(ConfigWeb cw, String name) {
		try {
			Object sc = getServletContext(cw);
			CFMLEngine eng = CFMLEngineFactory.getInstance();
			return eng.getClassUtil().callMethod(sc, eng.getCastUtil().toKey("getAttribute"), new Object[] { name });
		}
		catch (PageException e) {
			throw new RuntimeException("Failed to get attribute [" + name + "] from ServletContext", e);
		}
	}

	/**
	 * Set attribute on ServletContext using reflection
	 */
	public static void setServletContextAttribute(ConfigWeb cw, String name, Object value) {
		try {
			Object sc = getServletContext(cw);
			if (sc == null) return;
			CFMLEngine eng = CFMLEngineFactory.getInstance();
			eng.getClassUtil().callMethod(sc, eng.getCastUtil().toKey("setAttribute"), new Object[] { name, value });
		}
		catch (PageException e) {
			throw new RuntimeException("Failed to set attribute [" + name + "] on ServletContext", e);
		}
	}

	/**
	 * Check whether the given Tomcat ServerContainer already has a /ws/* endpoint mapping registered
	 * (used when upgrading live from an older extension version that only recorded the endpoint class
	 * in System.getProperties() rather than as a ServletContext attribute).
	 */
	public static boolean hasWsEndpointMapping(Object oServerContainer) {
		if (oServerContainer == null) return false;
		try {
			Method m = oServerContainer.getClass().getMethod("findMapping", String.class);
			return m.invoke(oServerContainer, "/ws/_lucee_probe") != null;
		}
		catch (Throwable t) {
			return false;
		}
	}

	public static short getContainerType(ConfigWeb cw) {
		if (containerType == TYPE_UNDEFINED) {
			Object oServerContainer = getServletContextAttribute(cw, "javax.websocket.server.ServerContainer");
			if (oServerContainer == null) oServerContainer = getServletContextAttribute(cw, "jakarta.websocket.server.ServerContainer");

			/*
			 * if (oServerContainer == null) { print.e("+++++++++++++++++++++++++"); Enumeration e =
			 * cw.getServletContext().getAttributeNames(); while (e.hasMoreElements()) { Object n =
			 * e.nextElement(); print.e(n); } }
			 */

			if (oServerContainer instanceof jakarta.websocket.server.ServerContainer) {
				containerType = TYPE_JAKARTA;
			}
			else if (oServerContainer instanceof javax.websocket.server.ServerContainer) {
				containerType = TYPE_JAVAX;
			}
			else {
				ClassUtil util = CFMLEngineFactory.getInstance().getClassUtil();
				if (oServerContainer == null) containerType = TYPE_NOT_AVAILABLE;
				else if (util.isInstaneOf(oServerContainer.getClass(), "jakarta.websocket.server.ServerContainer")) containerType = TYPE_JAKARTA;
				else if (util.isInstaneOf(oServerContainer.getClass(), "javax.websocket.server.ServerContainer")) containerType = TYPE_JAVAX;
				else containerType = TYPE_NOT_AVAILABLE;
			}
		}
		return containerType;
	}

	public static Struct getInfoSession(ConfigWeb config, CFMLEngine eng, Object session, boolean addRaw) {
		if (WSUtil.getContainerType(config) == WSUtil.TYPE_JAKARTA) return getInfoSessionJakarta(eng, session, addRaw);
		return getInfoSessionJavax(eng, session, addRaw);
	}

	private static Struct getInfoSessionJakarta(CFMLEngine eng, Object session, boolean addRaw) {

		// sessions
		jakarta.websocket.Session s = (jakarta.websocket.Session) session;
		try {
			// we only report open sessions
			if (!s.isOpen()) return null;
			Struct sct = eng.getCreationUtil().createStruct();
			sct.setEL("id", s.getId());
			sct.setEL("negotiatedSubprotocol", s.getNegotiatedSubprotocol());
			sct.setEL("protocolVersion", s.getProtocolVersion());
			sct.setEL("queryString", s.getQueryString());
			sct.setEL("maxBinaryMessageBufferSize", s.getMaxBinaryMessageBufferSize());
			sct.setEL("maxIdleTimeout", s.getMaxIdleTimeout());
			sct.setEL("maxTextMessageBufferSize", s.getMaxTextMessageBufferSize());
			sct.setEL("requestURI", s.getRequestURI().toASCIIString());

			// asyncRemote
			jakarta.websocket.RemoteEndpoint.Async as = s.getAsyncRemote();
			if (as != null) {
				Struct sctAs = eng.getCreationUtil().createStruct();
				sct.setEL("asyncRemote", sctAs);
				sctAs.setEL("batchingAllowed", as.getBatchingAllowed());
				sctAs.setEL("sendTimeout", as.getSendTimeout());
			}

			// BasicRemote
			jakarta.websocket.RemoteEndpoint.Basic br = s.getBasicRemote();
			if (br != null) {
				Struct sctBr = eng.getCreationUtil().createStruct();
				sct.setEL("basicRemote", sctBr);
				sctBr.setEL("batchingAllowed", br.getBatchingAllowed());
			}

			// PathParameters
			Map<String, String> pp = s.getPathParameters();
			if (pp != null && pp.size() > 0) {
				Struct sctPp = eng.getCreationUtil().createStruct();
				sct.setEL("pathParameters", sctPp);
				for (Entry<String, String> e: pp.entrySet()) {
					sctPp.setEL(e.getKey(), e.getValue());
				}
			}

			// RequestParameterMap
			Map<String, List<String>> rpm = s.getRequestParameterMap();
			if (rpm != null && rpm.size() > 0) {
				Struct sctRpm = eng.getCreationUtil().createStruct();
				sct.setEL("requestParameter", sctRpm);
				for (Entry<String, List<String>> e: rpm.entrySet()) {
					sctRpm.setEL(e.getKey(), e.getValue());
				}
			}

			// UserPrincipal
			Principal up = s.getUserPrincipal();
			if (up != null) {
				sct.setEL("userPrincipal", up.getName());
			}

			// UserProperties
			Map<String, Object> up2 = s.getUserProperties();
			if (up2 != null && up2.size() > 0) {
				Struct sctUp = eng.getCreationUtil().createStruct();
				sct.setEL("userProperties", sctUp);
				for (Entry<String, Object> e: up2.entrySet()) {
					sctUp.setEL(e.getKey(), e.getValue());
				}
			}

			if (addRaw) sct.setEL("raw", s);
			return sct;
		}
		catch (IllegalStateException ise) {
			// this happens when a session get closed while reading the data, unlikely because we check "isOpen"
			// before but possible.
		}
		return null;
	}

	private static Struct getInfoSessionJavax(CFMLEngine eng, Object session, boolean addRaw) {

		// sessions
		javax.websocket.Session s = (javax.websocket.Session) session;
		try {
			// we only report open sessions
			if (!s.isOpen()) return null;
			Struct sct = eng.getCreationUtil().createStruct();
			sct.setEL("id", s.getId());
			sct.setEL("negotiatedSubprotocol", s.getNegotiatedSubprotocol());
			sct.setEL("protocolVersion", s.getProtocolVersion());
			sct.setEL("queryString", s.getQueryString());
			sct.setEL("maxBinaryMessageBufferSize", s.getMaxBinaryMessageBufferSize());
			sct.setEL("maxIdleTimeout", s.getMaxIdleTimeout());
			sct.setEL("maxTextMessageBufferSize", s.getMaxTextMessageBufferSize());
			sct.setEL("requestURI", s.getRequestURI().toASCIIString());

			// asyncRemote
			javax.websocket.RemoteEndpoint.Async as = s.getAsyncRemote();
			if (as != null) {
				Struct sctAs = eng.getCreationUtil().createStruct();
				sct.setEL("asyncRemote", sctAs);
				sctAs.setEL("batchingAllowed", as.getBatchingAllowed());
				sctAs.setEL("sendTimeout", as.getSendTimeout());
			}

			// BasicRemote
			javax.websocket.RemoteEndpoint.Basic br = s.getBasicRemote();
			if (br != null) {
				Struct sctBr = eng.getCreationUtil().createStruct();
				sct.setEL("basicRemote", sctBr);
				sctBr.setEL("batchingAllowed", br.getBatchingAllowed());
			}

			// PathParameters
			Map<String, String> pp = s.getPathParameters();
			if (pp != null && pp.size() > 0) {
				Struct sctPp = eng.getCreationUtil().createStruct();
				sct.setEL("pathParameters", sctPp);
				for (Entry<String, String> e: pp.entrySet()) {
					sctPp.setEL(e.getKey(), e.getValue());
				}
			}

			// RequestParameterMap
			Map<String, List<String>> rpm = s.getRequestParameterMap();
			if (rpm != null && rpm.size() > 0) {
				Struct sctRpm = eng.getCreationUtil().createStruct();
				sct.setEL("requestParameter", sctRpm);
				for (Entry<String, List<String>> e: rpm.entrySet()) {
					sctRpm.setEL(e.getKey(), e.getValue());
				}
			}

			// UserPrincipal
			Principal up = s.getUserPrincipal();
			if (up != null) {
				sct.setEL("userPrincipal", up.getName());
			}

			// UserProperties
			Map<String, Object> up2 = s.getUserProperties();
			if (up2 != null && up2.size() > 0) {
				Struct sctUp = eng.getCreationUtil().createStruct();
				sct.setEL("userProperties", sctUp);
				for (Entry<String, Object> e: up2.entrySet()) {
					sctUp.setEL(e.getKey(), e.getValue());
				}
			}

			if (addRaw) sct.setEL("raw", s);
			return sct;
		}
		catch (IllegalStateException ise) {
			// this happens when a session get closed while reading the data, unlikely because we check "isOpen"
			// before but possible.
		}
		return null;
	}

}
