import { useEffect, useMemo, useRef, useState } from "react";
import { Link, useNavigate } from "react-router-dom";

import { register as registerApi, setToken } from "../api/auth";
import styles from "./LoginPage.module.css";

const USER_RE = /^[A-Za-z0-9_.-]{3,32}$/;

function validatePassword(p) {
  if (p.length < 8 || p.length > 128) {
    return "Password must be 8–128 characters.";
  }
  if (!/[A-Za-z]/.test(p)) {
    return "Password must contain at least one letter.";
  }
  if (!/\d/.test(p)) {
    return "Password must contain at least one digit.";
  }
  return "";
}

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

export default function RegisterPage() {
  const navigate = useNavigate();
  const [username, setUsername] = useState("");
  const [password, setPassword] = useState("");
  const [confirmPassword, setConfirmPassword] = useState("");
  const [showPassword, setShowPassword] = useState(false);
  const [showConfirm, setShowConfirm] = useState(false);
  const [touchedConfirm, setTouchedConfirm] = useState(false);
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

  const confirmMismatch =
    touchedConfirm && confirmPassword.length > 0 && password !== confirmPassword;

  const usernameError = useMemo(() => {
    const u = username.trim().toLowerCase();
    if (!u) {
      return "";
    }
    if (!USER_RE.test(u)) {
      return "3–32 characters: letters, digits, _ . -";
    }
    return "";
  }, [username]);

  const passwordError = useMemo(() => {
    if (!password) {
      return "";
    }
    return validatePassword(password);
  }, [password]);

  const canSubmit =
    !usernameError &&
    !passwordError &&
    !confirmMismatch &&
    username.trim().length >= 3 &&
    password.length >= 8 &&
    confirmPassword.length > 0 &&
    password === confirmPassword;

  async function handleSubmit(e) {
    e.preventDefault();
    setError("");
    setTouchedConfirm(true);
    if (!canSubmit) {
      triggerShake();
      return;
    }
    setLoading(true);
    setRipple(true);
    window.setTimeout(() => setRipple(false), 650);
    try {
      const data = await registerApi(username.trim().toLowerCase(), password);
      setToken(data.access_token);
      navigate("/dashboard", { replace: true });
    } catch (err) {
      const detail = err?.response?.data?.detail;
      const reason = typeof detail === "object" ? detail?.reason : null;
      if (reason === "USERNAME_TAKEN") {
        setError("That username is already taken.");
      } else if (reason === "REGISTRATION_DISABLED") {
        setError("Registration is disabled on this server.");
      } else if (reason === "RATE_LIMITED") {
        setError("Too many attempts. Try again later.");
      } else if (err?.response?.status === 422) {
        setError("Check username and password rules.");
      } else {
        setError(err?.message || "Registration failed.");
      }
      setPassword("");
      setConfirmPassword("");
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
              <h1 className={styles.title}>Create account</h1>
            </div>
          </div>
          <p className={styles.sub}>Join the dashboard and control devices in real-time</p>

          <form className={styles.form} onSubmit={handleSubmit} noValidate>
            <div className={styles.field}>
              <div className={styles.inputShell}>
                <span className={styles.inputIcon}>
                  <IconUser />
                </span>
                <div className={styles.inputMain}>
                  <input
                    id="reg-user"
                    className={styles.input}
                    name="username"
                    autoComplete="username"
                    placeholder=" "
                    value={username}
                    onChange={(e) => setUsername(e.target.value)}
                    required
                  />
                  <label className={styles.floatLabel} htmlFor="reg-user">
                    Username
                  </label>
                </div>
              </div>
              {usernameError ? <p className={styles.fieldHint}>{usernameError}</p> : null}
            </div>

            <div className={styles.field}>
              <div className={`${styles.inputShell} ${styles.passWrap}`}>
                <span className={styles.inputIcon}>
                  <IconLock />
                </span>
                <div className={styles.inputMain}>
                  <input
                    id="reg-pass"
                    className={styles.input}
                    name="password"
                    type={showPassword ? "text" : "password"}
                    autoComplete="new-password"
                    placeholder=" "
                    value={password}
                    onChange={(e) => setPassword(e.target.value)}
                    required
                  />
                  <label className={styles.floatLabel} htmlFor="reg-pass">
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
              {passwordError ? <p className={styles.fieldHint}>{passwordError}</p> : null}
            </div>

            <div className={styles.field}>
              <div className={`${styles.inputShell} ${styles.passWrap}`}>
                <span className={styles.inputIcon}>
                  <IconLock />
                </span>
                <div className={styles.inputMain}>
                  <input
                    id="reg-confirm"
                    className={styles.input}
                    name="confirmPassword"
                    type={showConfirm ? "text" : "password"}
                    autoComplete="new-password"
                    placeholder=" "
                    value={confirmPassword}
                    onChange={(e) => setConfirmPassword(e.target.value)}
                    onBlur={() => setTouchedConfirm(true)}
                    required
                  />
                  <label className={styles.floatLabel} htmlFor="reg-confirm">
                    Confirm password
                  </label>
                  <button
                    type="button"
                    className={styles.togglePw}
                    onClick={() => setShowConfirm((v) => !v)}
                    aria-label={showConfirm ? "Hide confirm password" : "Show confirm password"}
                  >
                    <IconEye open={showConfirm} />
                  </button>
                </div>
              </div>
              {confirmMismatch ? (
                <p className={styles.fieldHint} style={{ color: "rgba(254, 202, 202, 0.95)" }}>
                  Passwords do not match.
                </p>
              ) : null}
            </div>

            <button
              type="submit"
              className={`${styles.submit} ${ripple ? styles.submitRipple : ""}`}
              disabled={loading || !canSubmit}
            >
              {loading ? "Creating account…" : "Create account"}
            </button>
          </form>

          {error ? (
            <p className={styles.error} role="alert">
              {error}
            </p>
          ) : null}

          <div className={styles.footer}>
            <Link className={styles.link} to="/login">
              Back to sign in
            </Link>
          </div>
        </div>
      </div>
    </div>
  );
}
