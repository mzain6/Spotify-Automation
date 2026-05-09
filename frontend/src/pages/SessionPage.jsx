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
  
  const [isPaused, setIsPaused] = useState(false);
  const [followStatus, setFollowStatus] = useState("");
  const [activeSession, setActiveSession] = useState(null);
  const [currentTrack, setCurrentTrack] = useState({ name: "Not Playing", artist: "Waiting for bot..." });
  const [isLiked, setIsLiked] = useState(false);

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
      if (msg.type === "FOLLOW_UPDATE" || (msg.type === "STEP_LOG" && msg.step_name === "FOLLOW_UPDATE")) {
        const result = msg.message || "";
        if (result === "ALREADY_FOLLOWING") {
          setFollowStatus("Already Following");
        } else if (result === "FOLLOWED") {
          setFollowStatus("Followed!");
        } else {
          setFollowStatus(result);
        }
        setTimeout(() => setFollowStatus(""), 5000);
      }
      if (msg.type === "LIKE_UPDATE" || (msg.type === "STEP_LOG" && msg.step_name === "LIKE_UPDATE")) {
        const result = msg.message || "";
        if (result === "ALREADY_LIKED") {
          setFollowStatus("Already Liked");
        } else if (result === "LIKED") {
          setFollowStatus("Liked!");
        } else {
          setFollowStatus(result);
        }
        setTimeout(() => setFollowStatus(""), 5000);
      }
      if (msg.type === "SESSION_PAUSED") {
        setIsPaused(true);
      }
      if (msg.type === "SESSION_RESUMED") {
        setIsPaused(false);
      }
      if (msg.type === "COMMAND_DONE" || msg.type === "SESSION_DONE") {
        setActiveSession(null);
        setIsPaused(false);
        setCurrentTrack({ name: "Not Playing", artist: "Session Finished" });
      }
      if (msg.type === "TRACK_UPDATE" || (msg.type === "STEP_LOG" && msg.step_name === "TRACK_UPDATE")) {
        const message = msg.message || "";
        let trackInfo = message;
        let likedFlag = false;

        if (message.includes("|")) {
          const parts = message.split("|");
          trackInfo = parts[0];
          // Look for any part that contains "isLiked=" or "LIKED="
          const likePart = parts.find(p => p.toLowerCase().includes("liked="));
          if (likePart) {
            likedFlag = likePart.toLowerCase().includes("true");
          }
        }
        
        const [name, artist] = trackInfo.split(" - ");
        setCurrentTrack({ name: name || "Unknown", artist: artist || "" });
        setIsLiked(likedFlag);

        // Clear follow status after track change
        if (trackInfo !== currentTrack.name + " - " + currentTrack.artist) {
            setFollowStatus("");
        }
      }
    });

    const checkActiveSession = async () => {
      try {
        const res = await api.get("/api/sessions/active");
        if (res.data.active) {
          const { session, task } = res.data;
          setActiveSession(true);
          setSearchType(task.action_params.search_type);
          
          if (res.data.last_track) {
            const trackParts = res.data.last_track.split(" - ");
            setCurrentTrack({
              name: trackParts[0],
              artist: trackParts[1] || "Spotify Bot",
              status: "LIVE"
            });
            setIsLiked(res.data.is_liked);
          } else {
            // Set an initial state for the track while we wait for the next WS update
            setCurrentTrack({ 
              name: task.search_query, 
              artist: "Resuming Session...",
              status: "RESUMING" 
            });
          }
        }
      } catch (err) {
        console.error("Failed to check active session", err);
      }
    };

    checkActiveSession();

    return () => {
      unsubscribe();
      disconnectFrontendSocket();
    };
  }, []);

  const handlePause = () => {
    const devId = selectedDevices[0];
    if (!devId) return;
    sendWs({ type: "SESSION_CONTROL", action: "PAUSE", device_id: devId });
  };

  const handleResume = () => {
    const devId = selectedDevices[0];
    if (!devId) return;
    sendWs({ type: "SESSION_CONTROL", action: "RESUME", device_id: devId });
  };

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

  const handleDeleteSession = async (session) => {
    try {
      // If the session is currently running, send a stop command first
      if (session.status === 'running') {
        const devId = session.device_id;
        if (devId) {
          sendWs({ type: "STOP_SESSION", device_id: devId });
        }
      }
      await api.delete(`/sessions/${session.id}`);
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
            <button className={styles.backBtn} onClick={() => navigate("/dashboard")}>← DASHBOARD</button>
            <h1 className={styles.title}>SESSION <span>MANAGEMENT</span></h1>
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
            <h2 className={styles.cardTitle}>SCHEDULE NEW SESSION</h2>
            <form onSubmit={handleSchedule} className={styles.formSection}>
              <div className={styles.formGroup}>
                <label className={styles.label}>TASK NAME</label>
                <input 
                  className={styles.input} 
                  placeholder="e.g. Daily Artist Play" 
                  value={taskName}
                  onChange={(e) => setTaskName(e.target.value)}
                />
              </div>

              <div className={styles.formGroup}>
                <label className={styles.label}>SEARCH QUERY</label>
                <input 
                  className={styles.input} 
                  placeholder="Artist, Album or Playlist name" 
                  value={searchQuery}
                  onChange={(e) => setSearchQuery(e.target.value)}
                />
              </div>

              <div className={styles.formGroup}>
                <label className={styles.label}>ENTITY SELECTION</label>
                <div className={styles.optionGroup}>
                  {["SONG", "ARTIST", "PLAYLIST", "ALBUM"].map((t) => (
                    <button 
                      type="button"
                      key={t} 
                      className={`${styles.pill} ${searchType === t ? styles.active : ""}`}
                      onClick={() => setSearchType(t)}
                    >
                      {t}
                    </button>
                  ))}
                </div>
              </div>

              {/* Dynamic Artist Modes */}
              {searchType === "ARTIST" && (
                <div className={styles.subOptions}>
                  <label className={styles.label}>ARTIST MODE</label>
                  <div className={styles.optionGroup}>
                    {["CATALOG", "THIS_IS", "RADIO"].map((m) => (
                      <button 
                        type="button"
                        key={m} 
                        className={`${styles.pill} ${artistMode === m ? styles.active : ""}`}
                        onClick={() => setArtistMode(m)}
                      >
                        {m.replace("_", " ")}
                      </button>
                    ))}
                  </div>
                  <div style={{ marginTop: '16px' }}>
                    <label className={styles.checkWrap}>
                      <input 
                        type="checkbox" 
                        checked={followArtist}
                        onChange={(e) => setFollowArtist(e.target.checked)}
                      />
                      FOLLOW ARTIST
                    </label>
                  </div>
                </div>
              )}

              <div className={styles.timeRow}>
                <div className={styles.formGroup}>
                  <label className={styles.label}>START TIME</label>
                  <input 
                    type="time" 
                    className={styles.input} 
                    value={startTime}
                    onChange={(e) => setStartTime(e.target.value)}
                  />
                </div>
                <div className={styles.formGroup}>
                  <label className={styles.label}>END TIME</label>
                  <input 
                    type="time" 
                    className={styles.input} 
                    value={endTime}
                    onChange={(e) => setEndTime(e.target.value)}
                  />
                </div>
              </div>

              <button type="submit" className={styles.submitBtn}>SCHEDULE SESSION</button>
            </form>
          </section>

          {/* Card 2: Live Monitor */}
          <section className={`${styles.card} ${styles.monitorCard}`}>
            <h2 className={styles.cardTitle}>
              {activeSession && <div className={styles.devicePulse} />}
              {activeSession ? "ACTIVE SESSION MONITOR" : "LIVE MONITOR (IDLE)"}
            </h2>

            {!activeSession ? (
              <div className={styles.idleState}>
                <div className={styles.equalizer}>
                  <div className={styles.bar}></div>
                  <div className={styles.bar}></div>
                  <div className={styles.bar}></div>
                </div>
                <p style={{ color: "rgba(255,255,255,0.2)", fontSize: "0.9rem", fontWeight: 700 }}>
                  WAITING FOR SESSION...
                </p>
              </div>
            ) : (
              <div className={styles.nowPlaying}>
                <div className={styles.trackHeader}>
                  <h2 className={styles.trackName}>
                    {currentTrack.name}
                  </h2>
                </div>
                <p className={styles.artistName}>{currentTrack.artist}</p>

                <div className={styles.controls}>
                  {searchType !== "SONG" && (
                    <button className={styles.pill} onClick={handleSkip}>SKIP</button>
                  )}
                  <button className={`${styles.pill} ${styles.active}`} onClick={handleLike}>LIKE</button>
                  
                  {!isPaused ? (
                    <button className={styles.pill} onClick={handlePause}>PAUSE</button>
                  ) : (
                    <button className={styles.pill} onClick={handleResume}>PLAY</button>
                  )}

                  {searchType === "PLAYLIST" && (
                    <button className={styles.pill} onClick={handleAddPlaylist}>+ LIBRARY</button>
                  )}
                  
                  {searchType === "ARTIST" && (
                    <button className={styles.pill} onClick={handleFollow}>FOLLOW</button>
                  )}
                </div>

                <div className={styles.detailedStatusArea}>
                  {isLiked && !followStatus && (
                    <div className={styles.likeResultText}>
                      <span className={styles.statusLabel}>ALREADY LIKED:</span> {currentTrack.name}
                    </div>
                  )}
                  {followStatus && followStatus.includes("Liked") && (
                    <div className={styles.likeResultText}>
                      <span className={styles.statusLabel}>LIKED:</span> {currentTrack.name}
                    </div>
                  )}
                  {followStatus && followStatus.includes("Follow") && (
                    <div className={styles.likeResultText}>
                      <span className={styles.statusLabel}>STATUS:</span> {followStatus}
                    </div>
                  )}
                </div>
              </div>
            )}
          </section>
        </div>

        {/* Scheduled Sessions List */}
        <section className={styles.scheduledSection}>
          <h2 className={styles.cardTitle}>SCHEDULED SESSIONS</h2>
          <div className={styles.sessionList}>
            {scheduledSessions.length === 0 ? (
              <div className={styles.emptySessions}>
                <div className={styles.emptyIcon}>📅</div>
                <span>NO SESSIONS SCHEDULED YET</span>
              </div>
            ) : (
              scheduledSessions.map(s => (
                <div key={s.id} className={styles.sessionItem}>
                  <div className={styles.sessMainInfo}>
                    <span className={styles.sessName}>Session #{s.id}</span>
                    <div className={styles.sessMeta}>
                      <span className={styles.sessType}>{s.status === 'running' ? 'Active' : 'Scheduled'}</span>
                      <span className={styles.sessTime}>
                        {new Date(s.start_time).toLocaleTimeString([], {hour: '2-digit', minute:'2-digit'})} - 
                        {new Date(s.end_time).toLocaleTimeString([], {hour: '2-digit', minute:'2-digit'})}
                      </span>
                    </div>
                  </div>
                  <div className={styles.sessActions}>
                    <span className={`${styles.statusChip} ${styles[s.status]}`}>{s.status}</span>
                    <button onClick={() => handleDeleteSession(s)} className={styles.delBtn}>REMOVE</button>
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
