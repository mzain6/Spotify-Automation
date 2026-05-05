import axios from "axios";

import { clearToken, getToken } from "./auth";

const api = axios.create({
  baseURL: import.meta.env.VITE_API_BASE_URL || "http://localhost:8000",
});

api.interceptors.request.use((config) => {
  const token = getToken();
  if (token) {
    config.headers.Authorization = `Bearer ${token}`;
  }
  return config;
});

api.interceptors.response.use(
  (res) => res,
  (err) => {
    const status = err?.response?.status;
    const url = err?.config?.url || "";
    if (status === 401 && !url.includes("/login") && !url.includes("/register")) {
      clearToken();
      if (typeof window !== "undefined" && !window.location.pathname.startsWith("/login")) {
        window.location.assign("/login");
      }
    }
    return Promise.reject(err);
  },
);

/** WebSocket base (http→ws, https→wss), no trailing slash. */
export function getWsBaseUrl() {
  const base = import.meta.env.VITE_API_BASE_URL || "http://localhost:8000";
  return base.replace(/^https:/i, "wss:").replace(/^http:/i, "ws:").replace(/\/$/, "");
}

/** Same as {@link getWsBaseUrl} — for callers that expect a constant name. */
export const WS_BASE_URL = getWsBaseUrl();

export function getDevices() {
  return api.get("/devices");
}

export function sendCommand(device_id, action) {
  return api.post("/command", { device_id, action });
}

export function getTasks() {
  return api.get("/tasks");
}

export function createTask(body) {
  return api.post("/tasks", body);
}

export function sendRunCommand(taskId, deviceId) {
  return api.post("/send_command", { task_id: taskId, device_id: deviceId });
}

export function deleteTask(taskId) {
  return api.delete(`/tasks/${taskId}`);
}

export default api;
