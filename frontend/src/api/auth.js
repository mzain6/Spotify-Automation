const STORAGE_KEY = "access_token";

export function getToken() {
  return localStorage.getItem(STORAGE_KEY);
}

export function setToken(token) {
  if (token) {
    localStorage.setItem(STORAGE_KEY, token);
  } else {
    localStorage.removeItem(STORAGE_KEY);
  }
}

export function clearToken() {
  localStorage.removeItem(STORAGE_KEY);
}

export async function login(username, password) {
  const { default: api } = await import("./client");
  const { data } = await api.post("/login", { username, password });
  return data;
}

export async function register(username, password) {
  const { default: api } = await import("./client");
  const { data } = await api.post("/register", { username, password });
  return data;
}
