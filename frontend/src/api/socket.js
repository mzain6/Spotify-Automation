/**
 * Singleton WebSocket client for /ws/frontend (device registry + command events).
 */

import { getWsBaseUrl } from "./client";

const listeners = new Set();

let ws = null;
let reconnectMs = 1000;
const maxReconnectMs = 30_000;
let manuallyClosed = false;
let reconnectTimer = null;
/** JWT for `?token=` on `/ws/frontend` (set before connect). */
let authToken = null;

/** Single in-flight latency probe (matches PONG id). */
let pingInFlight = null;

function emit(message) {
  listeners.forEach((fn) => {
    try {
      fn(message);
    } catch {
      /* ignore subscriber errors */
    }
  });
}

export function setFrontendSocketAuthToken(token) {
  authToken = token || null;
}

function buildFrontendWsUrl() {
  const base = `${getWsBaseUrl()}/ws/frontend`;
  if (!authToken) {
    return base;
  }
  const sep = base.includes("?") ? "&" : "?";
  return `${base}${sep}token=${encodeURIComponent(authToken)}`;
}

/** Close existing socket and open a new one with the current auth token. */
export function reconnectFrontendSocketWithAuth(token) {
  if (typeof window === "undefined") {
    return;
  }
  authToken = token || null;
  manuallyClosed = false;
  if (reconnectTimer) {
    clearTimeout(reconnectTimer);
    reconnectTimer = null;
  }
  if (ws) {
    try {
      ws.close();
    } catch {
      /* ignore */
    }
    ws = null;
  }
  connectFrontendSocket();
}

export function connectFrontendSocket() {
  if (typeof window === "undefined") {
    return;
  }
  if (ws && (ws.readyState === WebSocket.OPEN || ws.readyState === WebSocket.CONNECTING)) {
    return;
  }
  manuallyClosed = false;
  const url = buildFrontendWsUrl();

  ws = new WebSocket(url);

  ws.onopen = () => {
    reconnectMs = 1000;
    if (reconnectTimer) {
      clearTimeout(reconnectTimer);
      reconnectTimer = null;
    }
    emit({ type: "__connection", status: "connected" });
  };

  ws.onmessage = (event) => {
    // Only emit if this is the current active socket
    if (event.target !== ws) {
      try { event.target.close(); } catch(e) {}
      return;
    }
    try {
      const data = JSON.parse(event.data);
      if (data.type === "PONG" && pingInFlight && data.id === pingInFlight.id) {
        window.clearTimeout(pingInFlight.timeoutId);
        const ms = Math.round(performance.now() - pingInFlight.t0);
        pingInFlight.resolve(ms);
        pingInFlight = null;
        emit({ type: "__rtt", ms });
        return;
      }
      emit(data);
    } catch {
      /* ignore malformed */
    }
  };

  ws.onerror = () => {
    emit({ type: "__connection", status: "reconnecting" });
  };

  ws.onclose = () => {
    if (pingInFlight) {
      window.clearTimeout(pingInFlight.timeoutId);
      pingInFlight.reject(new Error("WebSocket closed"));
      pingInFlight = null;
    }
    emit({ type: "__connection", status: "disconnected" });
    ws = null;
    if (manuallyClosed) {
      return;
    }
    emit({ type: "__connection", status: "reconnecting" });
    reconnectTimer = window.setTimeout(() => {
      reconnectTimer = null;
      reconnectMs = Math.min(reconnectMs * 2, maxReconnectMs);
      connectFrontendSocket();
    }, reconnectMs);
  };
}

export function disconnectFrontendSocket() {
  manuallyClosed = true;
  if (reconnectTimer) {
    clearTimeout(reconnectTimer);
    reconnectTimer = null;
  }
  ws?.close();
  ws = null;
}

export function sendWs(payload) {
  if (!ws || ws.readyState !== WebSocket.OPEN) {
    throw new Error("WebSocket is not connected");
  }
  ws.send(JSON.stringify(payload));
}

export function subscribe(handler) {
  listeners.add(handler);
  return () => listeners.delete(handler);
}

export function requestDeviceRegistry() {
  sendWs({ type: "REQUEST_REGISTRY" });
}

/**
 * Round-trip latency to the backend over the frontend WebSocket (PING/PONG).
 * Rejects if socket is not open, a ping is already in flight, or the probe times out.
 */
export function measureWsLatency() {
  return new Promise((resolve, reject) => {
    if (!ws || ws.readyState !== WebSocket.OPEN) {
      reject(new Error("WebSocket is not connected"));
      return;
    }
    if (pingInFlight) {
      reject(new Error("Ping already in flight"));
      return;
    }
    const id = crypto.randomUUID();
    const t0 = performance.now();
    const timeoutId = window.setTimeout(() => {
      if (pingInFlight?.id === id) {
        pingInFlight = null;
        reject(new Error("PING timeout"));
      }
    }, 8000);
    pingInFlight = {
      id,
      t0,
      timeoutId,
      resolve: (ms) => {
        window.clearTimeout(timeoutId);
        resolve(ms);
      },
      reject,
    };
    try {
      ws.send(JSON.stringify({ type: "PING", id }));
    } catch (err) {
      window.clearTimeout(timeoutId);
      pingInFlight = null;
      reject(err);
    }
  });
}
