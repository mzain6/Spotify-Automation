import { useEffect, useRef, useState } from "react";
import { Link, useNavigate } from "react-router-dom";

import { login as loginApi, setToken } from "../api/auth";
import styles from "./LoginPage.module.css";

function IconUser() {
  return (
    <svg width="20" height="20" viewBox="0 0 24 24" fill="none" aria-hidden="true">
      <path
        d="M12 12a4 4 0 1 0-4-4 4 4 0 0 0 4 4ZM4 20.5v-.5a8 8 0 0 1 16 0v.5"
        stroke="currentColor"
        strokeWidth="1.75"
        strokeLinecap="round"
        strokeLinejoin="round"
      />
    </svg>
  );
}

function IconLock() {
  return (
    <svg width="20" height="20" viewBox="0 0 24 24" fill="none" aria-hidden="true">
      <rect
        x="5"
        y="11"
        width="14"
        height="10"
        rx="2"
        stroke="currentColor"
        strokeWidth="1.75"
      />
      <path
        d="M8 11V8a4 4 0 0 1 8 0v3"
        stroke="currentColor"
        strokeWidth="1.75"
        strokeLinecap="round"
      />
    </svg>
  );
}

function IconEye({ open }) {
  if (open) {
    return (
      <svg width="20" height="20" viewBox="0 0 24 24" fill="none" aria-hidden="true">
        <path
          d="M3 12s4-6 9-6 9 6 9 6-4 6-9 6-9-6-9-6Z"
          stroke="currentColor"
          strokeWidth="1.75"
          strokeLinejoin="round"
        />
        <circle cx="12" cy="12" r="2.5" fill="currentColor" />
      </svg>
    );
  }
  return (
    <svg width="20" height="20" viewBox="0 0 24 24" fill="none" aria-hidden="true">
      <path
        d="M3 3l18 18M10.6 10.6a2 2 0 0 0 2.8 2.8M9.9 5.1A9.3 9.3 0 0 1 12 5c5 0 9 6 9 6a17 17 0 0 1-3.9 4.1M6.2 6.2C4.2 7.7 3 10 3 12s4 6 9 6c1.1 0 2.1-.2 3.1-.5"
        stroke="currentColor"
        strokeWidth="1.75"
        strokeLinecap="round"
      />
    </svg>
  );
}

export default function LoginPage() {
  const navigate = useNavigate();
  const [username, setUsername] = useState("");
  const [password, setPassword] = useState("");
  const [showPassword, setShowPassword] = useState(false);
  const [error, setError] = useState("");
  const [loading, setLoading] = useState(false);
  const [shake, setShake] = useState(false);
  const [ripple, setRipple] = useState(false);
  const shakeTimer = useRef(null);

  useEffect(() => {
    return () => {
      if (shakeTimer.current) {
        window.clearTimeout(shakeTimer.current);
      }
    };
  }, []);

  function triggerShake() {
    setShake(true);
    if (shakeTimer.current) {
      window.clearTimeout(shakeTimer.current);
    }
    shakeTimer.current = window.setTimeout(() => setShake(false), 600);
  }

  async function handleSubmit(e) {
    e.preventDefault();
    setError("");
    setLoading(true);
    setRipple(true);
    window.setTimeout(() => setRipple(false), 650);
    try {
      const data = await loginApi(username.trim().toLowerCase(), password);
      setToken(data.access_token);
      navigate("/dashboard", { replace: true });
    } catch (err) {
      const reason = err?.response?.data?.detail?.reason;
      setError(
        reason === "INVALID_CREDENTIALS"
          ? "Invalid username or password."
          : err?.response?.data?.detail?.message ||
              err?.message ||
              "Login failed.",
      );
      triggerShake();
    } finally {
      setLoading(false);
    }
  }

  return (
    <div className={styles.page}>
      <div className={styles.ambient} aria-hidden="true">
        <div className={`${styles.orb} ${styles.orb1}`} />
        <div className={`${styles.orb} ${styles.orb2}`} />
        <div className={`${styles.orb} ${styles.orb3}`} />
      </div>
      <div className={styles.waveform} aria-hidden="true" />

      <div className={`${styles.card} ${shake ? styles.cardShake : ""}`}>
        <div className={styles.cardInner}>
          <div className={styles.brandRow}>
            <div className={styles.badge} aria-hidden="true">
              ♪
            </div>
            <div className={styles.brandText}>
              <span className={styles.brandName}>Spotify Remote</span>
              <h1 className={styles.title}>Sign in</h1>
            </div>
          </div>
          <p className={styles.sub}>Control your devices in real-time</p>

          <form className={styles.form} onSubmit={handleSubmit} noValidate>
            <div className={styles.field}>
              <div className={styles.inputShell}>
                <span className={styles.inputIcon}>
                  <IconUser />
                </span>
                <div className={styles.inputMain}>
                  <input
                    id="login-user"
                    className={styles.input}
                    name="username"
                    autoComplete="username"
                    placeholder=" "
                    value={username}
                    onChange={(e) => setUsername(e.target.value)}
                    required
                  />
                  <label className={styles.floatLabel} htmlFor="login-user">
                    Username
                  </label>
                </div>
              </div>
            </div>

            <div className={styles.field}>
              <div className={`${styles.inputShell} ${styles.passWrap}`}>
                <span className={styles.inputIcon}>
                  <IconLock />
                </span>
                <div className={styles.inputMain}>
                  <input
                    id="login-pass"
                    className={styles.input}
                    name="password"
                    type={showPassword ? "text" : "password"}
                    autoComplete="current-password"
                    placeholder=" "
                    value={password}
                    onChange={(e) => setPassword(e.target.value)}
                    required
                  />
                  <label className={styles.floatLabel} htmlFor="login-pass">
                    Password
                  </label>
                  <button
                    type="button"
                    className={styles.togglePw}
                    onClick={() => setShowPassword((v) => !v)}
                    aria-label={showPassword ? "Hide password" : "Show password"}
                  >
                    <IconEye open={showPassword} />
                  </button>
                </div>
              </div>
            </div>

            <button
              type="submit"
              className={`${styles.submit} ${ripple ? styles.submitRipple : ""}`}
              disabled={loading}
            >
              {loading ? "Signing in…" : "Sign in"}
            </button>
          </form>

          {error ? (
            <p className={styles.error} role="alert">
              {error}
            </p>
          ) : null}

          <div className={styles.footer}>
            <Link className={styles.link} to="/register">
              Create an account
            </Link>
          </div>
        </div>
      </div>
    </div>
  );
}
