import { useState, useEffect, useCallback } from "react";
import { useNavigate } from "react-router-dom";
import styles from "./SessionPage.module.css";
import { subscribe, disconnectFrontendSocket, reconnectFrontendSocketWithAuth, sendWs } from "../api/socket";
import { getToken } from "../api/auth";
import DeviceSelector from "../components/DeviceSelector";
import api, { getTasks, sendRunCommand } from "../api/client";

export default function SessionPage() {
  const navigate = useNavigate();
  const [taskName, setTaskName] = useState("");
  const [searchQuery, setSearchQuery] = useState("");
  const [searchType, setSearchType] = useState("SONG");
  const [artistMode, setArtistMode] = useState("CATALOG"); // CATALOG, THIS_IS, RADIO
  const [followArtist, setFollowArtist] = useState(false);
  const [startTime, setStartTime] = useState("");
  const [endTime, setEndTime] = useState("");
  const [registry, setRegistry] = useState([]);
  const [selectedDevices, setSelectedDevices] = useState([]);
  const [scheduledSessions, setScheduledSessions] = useState([]);
  
  const [activeSession, setActiveSession] = useState(null); // Mock state for design
  const [currentTrack, setCurrentTrack] = useState({ name: "Not Playing", artist: "Waiting for bot..." });

  const fetchSessions = useCallback(async () => {
    try {
      const res = await api.get("/sessions");
      setScheduledSessions(res.data);
    } catch (e) {
      console.error("Failed to fetch sessions", e);
    }
  }, []);

  useEffect(() => {
    const token = getToken();
    reconnectFrontendSocketWithAuth(token);
    fetchSessions();

    const unsubscribe = subscribe((msg) => {
      if (msg.type === "DEVICE_REGISTRY") {
        setRegistry(msg.devices || []);
      }
      if (msg.type === "STEP_LOG" || msg.type === "STEP_OK" || msg.type === "TRACK_UPDATE") {
        if (msg.track_name) {
          const isLiked = msg.already_liked || msg.like_state === "already_liked" || msg.like_state === "liked";
          const statusPrefix = (msg.already_liked || msg.like_state === "already_liked") ? "❤️ Already Liked: " : "";
          
          setCurrentTrack({ 
            name: msg.track_name, 
            artist: msg.artist_name || "Spotify Bot",
            status: statusPrefix 
          });
          setActiveSession(true);
        }
      }
      if (msg.type === "COMMAND_DONE" || msg.type === "SESSION_DONE") {
        setActiveSession(null);
        setCurrentTrack({ name: "Not Playing", artist: "Session Finished" });
      }
    });

    return () => {
      unsubscribe();
      disconnectFrontendSocket();
    };
  }, []);

  const handleSchedule = async (e) => {
    e.preventDefault();
    if (selectedDevices.length === 0) {
      alert("Please select a device first!");
      return;
    }
    
    try {
      // 1. Create the Task
      const taskRes = await api.post("/tasks", {
        task_name: taskName || `Session Task ${new Date().toLocaleTimeString()}`,
        action_type: searchType === "CREATE_PLAYLIST" ? "create_playlist" : "SEARCH_AND_PLAY",
        search_query: searchQuery,
        action_params: {
          search_type: searchType,
          artist_mode: artistMode,
          follow_artist: followArtist
        }
      });

      const taskId = taskRes.data.id;

      // 2. Robust Time Formatting
      const formatToIso = (timeStr) => {
        if (!timeStr) return new Date().toISOString();
        const [hours, minutes] = timeStr.split(':');
        const d = new Date();
        d.setHours(parseInt(hours), parseInt(minutes), 0, 0);
        return d.toISOString();
      };

      const startIso = formatToIso(startTime);
      const endIso = formatToIso(endTime);

      // 3. Schedule the Session
      const payload = {
        task_id: taskId,
        device_id: selectedDevices[0],
        start_time: startIso,
        end_time: endIso
      };
      
      console.log("Sending session payload:", payload);
      await api.post("/sessions", payload);
      
      fetchSessions();
      alert("Session scheduled successfully!");
    } catch (err) {
      const errorMsg = err.response?.data?.detail?.message || err.response?.data?.detail?.reason || err.message;
      console.error("Schedule error details:", err.response?.data || err);
      alert(`Failed to schedule session: ${errorMsg}`);
    }
  };

  const handleSkip = () => {
    const devId = selectedDevices[0];
    if (!devId) return;
    try {
      sendWs({ type: "SESSION_CONTROL", action: "SKIP", device_id: devId });
    } catch (e) {
      console.error("Failed to send SKIP", e);
    }
  };

  const handleLike = () => {
    const devId = selectedDevices[0];
    if (!devId) return;
    try {
      sendWs({ type: "SESSION_CONTROL", action: "LIKE", device_id: devId });
    } catch (e) {
      console.error("Failed to send LIKE", e);
    }
  };

  const handleFollow = () => {
    const devId = selectedDevices[0];
    if (!devId) return;
    try {
      sendWs({ type: "SESSION_CONTROL", action: "FOLLOW", device_id: devId });
    } catch (e) {
      console.error("Failed to send FOLLOW", e);
    }
  };

  const handleStop = () => {
    const devId = selectedDevices[0];
    if (!devId) return;
    try {
      sendWs({ type: "STOP_SESSION", device_id: devId });
    } catch (e) {
      console.error("Failed to send STOP_SESSION", e);
    }
  };

  const handleAddPlaylist = () => {
    const devId = selectedDevices[0];
    if (!devId) return;
    try {
      sendWs({ type: "SESSION_CONTROL", action: "ADD_TO_LIBRARY", device_id: devId });
    } catch (e) {
      console.error("Failed to send ADD_TO_LIBRARY", e);
    }
  };

  const handleDeleteSession = async (id) => {
    try {
      await api.delete(`/sessions/${id}`);
      fetchSessions();
    } catch (e) {
      console.error("Delete failed", e);
    }
  };

  const handleRefreshRegistry = () => {
    // This usually triggers the backend to broadcast the registry
    const token = getToken();
    reconnectFrontendSocketWithAuth(token);
  };

  return (
    <main className={styles.shell}>
      <div className={styles.inner}>
        <header className={styles.header}>
          <div>
            <button className={styles.backBtn} onClick={() => navigate("/dashboard")}>← Dashboard</button>
            <h1 className={styles.title}>Session Management</h1>
          </div>
        </header>

        <div className={styles.grid}>
          {/* Card 0: Device Selection */}
          <section className={styles.deviceSection}>
            <DeviceSelector 
              devices={registry}
              selectedDevices={selectedDevices} 
              onSelectionChange={setSelectedDevices} 
              onRefresh={handleRefreshRegistry}
            />
          </section>

          {/* Card 1: Scheduler */}
          <section className={styles.card}>
            <h2 className={styles.cardTitle}>Schedule New Session</h2>
            <form onSubmit={handleSchedule}>
              <div className={styles.formGroup}>
                <label className={styles.label}>Task Name</label>
                <input 
                  className={styles.input} 
                  placeholder="e.g. Daily Artist Play" 
                  value={taskName}
                  onChange={(e) => setTaskName(e.target.value)}
                />
              </div>

              <div className={styles.formGroup}>
                <label className={styles.label}>Search Query</label>
                <input 
                  className={styles.input} 
                  placeholder="Artist, Album or Playlist name" 
                  value={searchQuery}
                  onChange={(e) => setSearchQuery(e.target.value)}
                />
              </div>

              <label className={styles.label}>Entity Selection</label>
              <div className={styles.optionGroup}>
                {["SONG", "ARTIST", "PLAYLIST", "ALBUM", "CREATE_PLAYLIST"].map((t) => (
                  <div 
                    key={t} 
                    className={`${styles.radioBtn} ${searchType === t ? styles.active : ""}`}
                    onClick={() => setSearchType(t)}
                  >
                    {t === "CREATE_PLAYLIST" ? "CREATE PLAYLIST" : t}
                  </div>
                ))}
              </div>

              {/* Dynamic Artist Modes */}
              {searchType === "ARTIST" && (
                <div className={styles.subOptions}>
                  <label className={styles.label}>Artist Mode</label>
                  <div className={styles.optionGroup}>
                    {["CATALOG", "THIS_IS", "RADIO"].map((m) => (
                      <div 
                        key={m} 
                        className={`${styles.radioBtn} ${artistMode === m ? styles.active : ""}`}
                        onClick={() => setArtistMode(m)}
                      >
                        {m.replace("_", " ")}
                      </div>
                    ))}
                  </div>
                  <div style={{ marginTop: '12px' }}>
                    <label className={styles.checkWrap}>
                      <input 
                        type="checkbox" 
                        checked={followArtist}
                        onChange={(e) => setFollowArtist(e.target.checked)}
                      />
                      Follow Artist
                    </label>
                  </div>
                </div>
              )}

              <div className={styles.timeRow}>
                <div className={styles.formGroup}>
                  <label className={styles.label}>Start Time</label>
                  <input 
                    type="time" 
                    className={styles.input} 
                    value={startTime}
                    onChange={(e) => setStartTime(e.target.value)}
                  />
                </div>
                <div className={styles.formGroup}>
                  <label className={styles.label}>End Time</label>
                  <input 
                    type="time" 
                    className={styles.input} 
                    value={endTime}
                    onChange={(e) => setEndTime(e.target.value)}
                  />
                </div>
              </div>

              <button type="submit" className={styles.submitBtn}>Schedule Session</button>
            </form>
          </section>

          {/* Card 2: Live Monitor */}
          <section className={`${styles.card} ${activeSession ? styles.liveCard : ""}`}>
            <h2 className={styles.cardTitle}>
              {activeSession && <div className={styles.pulse} />}
              {activeSession ? "Active Session Monitor" : "Live Monitor (Idle)"}
            </h2>

            <div className={styles.nowPlaying}>
              <div className={styles.trackName}>
                {currentTrack.status}{currentTrack.name}
              </div>
              <div className={styles.artistName}>{currentTrack.artist}</div>
            </div>

            {activeSession && (
              <div className={styles.controls}>
                <button 
                  className={styles.controlBtn} 
                  onClick={handleSkip}
                  disabled={!activeSession}
                >
                  Skip
                </button>
                <button 
                  className={`${styles.controlBtn} ${styles.likeBtn}`} 
                  onClick={handleLike}
                  disabled={!activeSession}
                >
                  Like
                </button>
                {searchType === "PLAYLIST" && (
                  <button 
                    className={`${styles.controlBtn} ${styles.addBtn}`} 
                    onClick={handleAddPlaylist}
                    disabled={!activeSession}
                  >
                    Add Playlist
                  </button>
                )}
                <button 
                  className={styles.followBtn} 
                  onClick={handleFollow}
                  disabled={!activeSession}
                >
                  Follow
                </button>
                <button 
                  className={`${styles.controlBtn} ${styles.stopBtn}`} 
                  onClick={handleStop}
                  disabled={!activeSession}
                >
                  Stop
                </button>
              </div>
            )}

            {!activeSession && (
              <p style={{ textAlign: "center", color: "rgba(255,255,255,0.3)", marginTop: "40px" }}>
                No active session running on this device.
              </p>
            )}
          </section>
        </div>

        {/* New Section: Scheduled Sessions */}
        <section className={styles.scheduledSection}>
          <h2 className={styles.cardTitle}>Scheduled Sessions</h2>
          <div className={styles.sessionList}>
            {scheduledSessions.length === 0 ? (
              <div className={styles.emptySessions}>No upcoming sessions found.</div>
            ) : (
              scheduledSessions.map(s => (
                <div key={s.id} className={styles.sessionItem}>
                  <div className={styles.sessionInfo}>
                    <span className={styles.sessName}>Session #{s.id}</span>
                    <span className={styles.sessDevice}>{s.device_id}</span>
                    <span className={styles.sessTime}>{new Date(s.start_time).toLocaleTimeString()} - {new Date(s.end_time).toLocaleTimeString()}</span>
                  </div>
                  <div className={styles.sessionStatus}>
                    <span className={`${styles.statusBadge} ${styles[s.status]}`}>{s.status}</span>
                    <button onClick={() => handleDeleteSession(s.id)} className={styles.delBtn}>Remove</button>
                  </div>
                </div>
              ))
            )}
          </div>
        </section>
      </div>
    </main>
  );
}
