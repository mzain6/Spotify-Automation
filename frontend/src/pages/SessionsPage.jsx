import React, { useState, useEffect } from "react";
import { useNavigate, Link } from "react-router-dom";
import styles from "./DashboardPage.module.css"; // Reuse dashboard styles for consistency
import { getToken, clearToken } from "../api/auth";
import { getDevices, getTasks } from "../api/client";

function IconCalendar() {
  return (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" aria-hidden>
      <rect x="3" y="4" width="18" height="18" rx="2" ry="2" stroke="currentColor" strokeWidth="2" />
      <line x1="16" y1="2" x2="16" y2="6" stroke="currentColor" strokeWidth="2" />
      <line x1="8" y1="2" x2="8" y2="6" stroke="currentColor" strokeWidth="2" />
      <line x1="3" y1="10" x2="21" y2="10" stroke="currentColor" strokeWidth="2" />
    </svg>
  );
}

export default function SessionsPage() {
  const navigate = useNavigate();
  const [devices, setDevices] = useState([]);
  const [tasks, setTasks] = useState([]);
  const [sessions, setSessions] = useState([]);
  const [loading, setLoading] = useState(true);

  // Form state
  const [selectedDevice, setSelectedDevice] = useState("");
  const [selectedTask, setSelectedTask] = useState("");
  const [startTime, setStartTime] = useState("09:00");
  const [endTime, setEndTime] = useState("17:00");
  const [searchFilter, setSearchFilter] = useState("SONG");

  useEffect(() => {
    async function init() {
      try {
        const [dRes, tRes] = await Promise.all([getDevices(), getTasks()]);
        setDevices(dRes.data);
        setTasks(tRes.data);
        setLoading(false);
      } catch (err) {
        console.error("Failed to load sessions data", err);
      } finally {
        setLoading(false);
      }
    }
    init();
  }, []);

  const handleLogout = () => {
    clearToken();
    navigate("/login");
  };

  // If we are loading, show a simplified premium loader
  if (loading) {
    return (
      <main className={styles.shell}>
        <div className={styles.inner} style={{ textAlign: "center", paddingTop: "100px" }}>
          <h1 className={styles.title} style={{ opacity: 0.5 }}>Loading Automation...</h1>
        </div>
      </main>
    );
  }

  return (
    <main className={styles.shell}>
      <div className={styles.ambient} aria-hidden>
        <div className={`${styles.blob} ${styles.blob1}`} />
        <div className={`${styles.blob} ${styles.blob2}`} />
        <div className={styles.waveform} />
      </div>

      <div className={styles.inner}>
        <header className={styles.header}>
          <div className={styles.titleBlock}>
            <h1 className={styles.title}>Automation Sessions</h1>
            <nav className={styles.navLinks} style={{ display: "flex", gap: "20px", marginTop: "10px" }}>
              <Link to="/dashboard" style={{ color: "#aaa", textDecoration: "none", fontSize: "0.9rem" }}>Dashboard</Link>
              <Link to="/sessions" style={{ color: "#1DB954", textDecoration: "none", fontSize: "0.9rem", fontWeight: "600" }}>Sessions</Link>
            </nav>
          </div>
          <button type="button" className={styles.logout} onClick={handleLogout}>
            Log out
          </button>
        </header>

        <div className={styles.grid}>
          <section className={styles.card}>
            <div className={styles.cardGlow} aria-hidden />
            <h2 className={styles.cardTitle}>Active Schedule</h2>
            <p className={styles.hint}>
              View and manage recurring automation windows for your devices.
            </p>
            
            {loading ? (
              <p className={styles.emptyTasks}>Loading schedules...</p>
            ) : sessions.length === 0 ? (
              <div style={{ textAlign: "center", padding: "40px 20px" }}>
                <p className={styles.emptyTasks}>No sessions scheduled yet.</p>
              </div>
            ) : (
              <div className={styles.taskList}>
                {/* Session cards would go here */}
              </div>
            )}
          </section>

          <section className={styles.card}>
            <div className={styles.cardGlow} aria-hidden />
            <h2 className={styles.cardTitle}>Create Session</h2>
            <form style={{ display: "flex", flexDirection: "column", gap: "20px" }}>
              <div className={styles.selectWrap}>
                <label className={styles.selectLabel}>Target Device</label>
                <select 
                  className={styles.selectNative}
                  value={selectedDevice}
                  onChange={(e) => setSelectedDevice(e.target.value)}
                >
                  <option value="">Select a device...</option>
                  {Array.isArray(devices) && devices.map(d => (
                    <option key={d.device_id} value={d.device_id}>
                      {d.label || d.device_id} ({d.status})
                    </option>
                  ))}
                </select>
                <span className={styles.selectArrow} aria-hidden />
              </div>

              <div className={styles.selectWrap}>
                <label className={styles.selectLabel}>Task to Repeat</label>
                <select 
                  className={styles.selectNative}
                  value={selectedTask}
                  onChange={(e) => setSelectedTask(e.target.value)}
                >
                  <option value="">Select a task...</option>
                  {Array.isArray(tasks) && tasks.map(t => (
                    <option key={t.id} value={t.id}>{t.task_name}</option>
                  ))}
                </select>
                <span className={styles.selectArrow} aria-hidden />
              </div>

              <div className={styles.filterGroup}>
                <label className={styles.filterLabel}>Search Filter</label>
                <div className={styles.filterChips}>
                  {["SONG", "PLAYLIST", "ARTIST"].map((f) => (
                    <button
                      key={f}
                      type="button"
                      className={`${styles.filterChip}${searchFilter === f ? " " + styles.activeChip : ""}`}
                      onClick={() => setSearchFilter(f)}
                    >
                      {f.charAt(0) + f.slice(1).toLowerCase()}
                    </button>
                  ))}
                </div>
              </div>

              <div className={styles.formGrid}>
                <div className={styles.floatWrap}>
                  <input
                    type="time"
                    className={styles.floatInput}
                    value={startTime}
                    onChange={(e) => setStartTime(e.target.value)}
                  />
                  <label className={styles.floatLabel}>Start Time</label>
                </div>
                <div className={styles.floatWrap}>
                  <input
                    type="time"
                    className={styles.floatInput}
                    value={endTime}
                    onChange={(e) => setEndTime(e.target.value)}
                  />
                  <label className={styles.floatLabel}>End Time</label>
                </div>
              </div>

              <button type="submit" className={styles.saveBtn} style={{ marginTop: "20px" }}>
                Schedule Session
              </button>
            </form>
          </section>
        </div>
      </div>
    </main>
  );
}
