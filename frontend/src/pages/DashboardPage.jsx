import { useCallback, useEffect, useRef, useState } from "react";
import { useNavigate } from "react-router-dom";

import { clearToken, getToken } from "../api/auth";
import { createTask, deleteTask, getTasks, sendRunCommand } from "../api/client";
import {
  disconnectFrontendSocket,
  measureWsLatency,
  reconnectFrontendSocketWithAuth,
  subscribe,
} from "../api/socket";
import DeviceSelector from "../components/DeviceSelector";
import styles from "./DashboardPage.module.css";

const REGISTRY_DEBOUNCE_MS = 350;

function setRippleOrigin(e) {
  const el = e.currentTarget;
  const r = el.getBoundingClientRect();
  el.style.setProperty("--rx", `${e.clientX - r.left}px`);
  el.style.setProperty("--ry", `${e.clientY - r.top}px`);
}

function IconPlay() {
  return (
    <svg width="18" height="18" viewBox="0 0 24 24" fill="currentColor" aria-hidden>
      <path d="M8 5.14v14.72a1 1 0 0 0 1.5.86l11.49-6.64a1 1 0 0 0 0-1.73L9.5 4.28a1 1 0 0 0-1.5.86Z" />
    </svg>
  );
}

function IconHeart() {
  return (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" aria-hidden>
      <path
        d="M20.84 4.61a5.5 5.5 0 0 0-7.78 0L12 5.67l-1.06-1.06a5.5 5.5 0 0 0-7.78 7.78l1.06 1.06L12 21.23l7.78-7.78 1.06-1.06a5.5 5.5 0 0 0 0-7.78Z"
        stroke="currentColor"
        strokeWidth="1.6"
        strokeLinecap="round"
        strokeLinejoin="round"
      />
    </svg>
  );
}

function IconTrash() {
  return (
    <svg width="14" height="14" viewBox="0 0 24 24" fill="none" aria-hidden>
      <path
        d="M3 6h18M19 6v14a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V6m3 0V4a2 2 0 0 1 2-2h4a2 2 0 0 1 2 2v2M10 11v6M14 11v6"
        stroke="currentColor"
        strokeWidth="2"
        strokeLinecap="round"
        strokeLinejoin="round"
      />
    </svg>
  );
}

function IconLike() {
  return (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" aria-hidden>
      <path
        d="M7 22V11M2 13v8a2 2 0 0 0 2 2h3M16.5 8.5l1.67-4.17a2 2 0 0 0-2.47-2.47L10 5.5V19h8.5a2.83 2.83 0 0 0 2.6-1.7l1.42-5.26a2 2 0 0 0-.48-1.87L17 10"
        stroke="currentColor"
        strokeWidth="1.6"
        strokeLinecap="round"
        strokeLinejoin="round"
      />
    </svg>
  );
}

const ACTION_LABELS = {
  LIKE_CURRENT_TRACK:  "Like current track on Spotify",
  spotify_like:        "Like current track on Spotify",
  LIKE_CURRENT_SONG:   "Like current track on Spotify",
  SEARCH_AND_PLAY:     "Search and play on Spotify",
  FOLLOW_PLAYLIST:     "Follow a playlist on Spotify",
  SAVE_TO_LIBRARY:     "Save current track to library",
  SKIP_TRACK:          "Skip track with probability",
  ADD_TO_PLAYLIST:     "Add current track to playlist",
  CREATE_PLAYLIST:     "Create a new playlist",
  PLAY_ALBUM:          "Search and play an album",
  OPEN_SEARCH:         "Open Spotify Search Page",
};

const NEEDS_QUERY = new Set([
  "SEARCH_AND_PLAY",
  "FOLLOW_PLAYLIST",
  "ADD_TO_PLAYLIST",
  "PLAY_ALBUM",
]);

function subtitleForAction(actionType) {
  if (!actionType) return "Custom action";
  return ACTION_LABELS[actionType] || String(actionType).replace(/_/g, " ");
}

function TaskTimeline({ feedback }) {
  if (!feedback || !feedback.steps || feedback.steps.length === 0) return null;

  return (
    <div className={styles.timeline}>
      {feedback.steps.map((step, idx) => {
        const isLatest = idx === feedback.steps.length - 1;
        const isRunning = feedback.state === "running" || feedback.state === "sending";
        return (
          <div
            key={step.id}
            className={`${styles.stepRow}${isLatest && isRunning ? " " + styles.pulse : ""}`}
            data-type={step.type}
          >
            <div className={styles.stepIndicator}>
              <div className={styles.stepDot} />
              {!isLatest && <div className={styles.stepLine} />}
            </div>
            <div className={styles.stepContent}>
              <span className={styles.stepText}>{step.text}</span>
              <span className={styles.stepTime}>{step.time}</span>
            </div>
          </div>
        );
      })}
    </div>
  );
}

export default function DashboardPage() {
  const navigate = useNavigate();
  const [registry, setRegistry] = useState([]);
  const [selectedDevices, setSelectedDevices] = useState([]);
  const [connectionStatus, setConnectionStatus] = useState("connecting");
  const [wsRttMs, setWsRttMs] = useState(null);
  const [tasks, setTasks] = useState([]);
  const [tasksLoading, setTasksLoading] = useState(true);
  const [completedOutputs, setCompletedOutputs] = useState([]);
  const [taskName, setTaskName] = useState("");
  const [actionType, setActionType] = useState("LIKE_CURRENT_TRACK");
  const [searchQuery, setSearchQuery] = useState("");
  const [playDuration, setPlayDuration] = useState("30");
  const [skipProbability, setSkipProbability] = useState("0.1");
  const [dailyLimit, setDailyLimit] = useState("");
  const [hourlyLimit, setHourlyLimit] = useState("");
  const [formErrors, setFormErrors] = useState({});
  const [runFeedback, setRunFeedback] = useState({});
  const [searchType, setSearchType] = useState("SONG"); // SONG, ARTIST, ALBUM, PLAYLIST
  const [artistMode, setArtistMode] = useState("CATALOG"); // CATALOG, THIS_IS, RADIO
  const [followArtist, setFollowArtist] = useState(false);
  const [likeSong, setLikeSong] = useState(false);
  /** command_id from /send_command -> task id (for WS STEP_* updates). */
  const pendingTaskByCommandRef = useRef(new Map());
  const taskMetaByIdRef = useRef(new Map());
  const completedOutputTimersRef = useRef(new Map());
  const registryDebounceRef = useRef(null);
  const pendingRegistryRef = useRef(null);

  const pushCompletedOutput = useCallback((taskId, taskName, text) => {
    const outputId = `${taskId}-${Date.now()}`;
    setCompletedOutputs((prev) => {
      // Prevent exact duplicates if they arrive within 5 seconds of each other
      const isDuplicate = prev.some(
        (entry) =>
          entry.taskId === taskId &&
          entry.text === text &&
          Date.now() - entry.createdAt < 5000
      );
      if (isDuplicate) return prev;

      return [
        {
          id: outputId,
          taskId,
          taskName,
          text,
          createdAt: Date.now(),
        },
        ...prev,
      ];
    });
    const timerId = window.setTimeout(() => {
      setCompletedOutputs((prev) => prev.filter((entry) => entry.id !== outputId));
      completedOutputTimersRef.current.delete(outputId);
    }, 60_000);
    completedOutputTimersRef.current.set(outputId, timerId);
  }, []);

  function labelForDevice(deviceId) {
    const row = registry.find((d) => d.device_id === deviceId);
    return row?.label || deviceId;
  }

  const loadTasks = useCallback(async () => {
    setTasksLoading(true);
    try {
      const { data } = await getTasks();
      setTasks(Array.isArray(data) ? data : []);
    } catch {
      setTasks([]);
    } finally {
      setTasksLoading(false);
    }
  }, []);

  useEffect(() => {
    const nextMap = new Map();
    tasks.forEach((task) => {
      nextMap.set(task.id, task);
    });
    taskMetaByIdRef.current = nextMap;
  }, [tasks]);

  useEffect(() => {
    const token = getToken();
    reconnectFrontendSocketWithAuth(token);
    const loadId = window.setTimeout(() => {
      void loadTasks();
    }, 0);

    const unsubscribe = subscribe((msg) => {
      if (msg.type === "__connection") {
        setConnectionStatus(msg.status || "unknown");
        if (msg.status !== "connected") {
          setWsRttMs(null);
        }
      }
      if (msg.type === "__rtt" && typeof msg.ms === "number") {
        setWsRttMs(msg.ms);
      }
      const cmdId = msg.command_id;
      if (cmdId && pendingTaskByCommandRef.current.has(cmdId)) {
        const taskId = pendingTaskByCommandRef.current.get(cmdId);
        // We need a helper to update feedback steps
        const addStep = (type, text, state) => {
          setRunFeedback((prev) => {
            const current = prev[taskId] || { steps: [] };
            return {
              ...prev,
              [taskId]: {
                state: state || current.state,
                steps: [
                  ...current.steps,
                  {
                    id: Math.random().toString(36).substr(2, 9),
                    type,
                    text,
                    time: new Date().toLocaleTimeString([], {
                      hour: "2-digit",
                      minute: "2-digit",
                      second: "2-digit",
                    }),
                  },
                ],
              },
            };
          });
        };

        if (msg.type === "STEP_STARTED") {
          addStep("START", msg.step_name || "Starting step...", "running");
        } else if (msg.type === "STEP_OK") {
          const name = msg.track_name || "";
          const detail = name ? `: ${name}` : "";
          addStep("OK", (msg.step_name || "Step successful") + detail, "running");

          // Only move to "Recent successful runs" if it's a LIKE task
          const taskMeta = taskMetaByIdRef.current.get(taskId);
          const isLikeTask = taskMeta?.action_type?.includes("LIKE");
          
          if (isLikeTask && (msg.like_state || msg.already_liked)) {
            const taskName = taskMeta?.task_name || `Task ${taskId}`;
            const text =
              msg.like_state === "already_liked" || msg.already_liked
                ? `Already liked${detail}`
                : `Liked${detail}`;
            pushCompletedOutput(taskId, taskName, text);
            setTasks((prevTasks) => prevTasks.filter((task) => task.id !== taskId));
          }
        } else if (msg.type === "STEP_FAILED") {
          addStep("FAIL", "Failed: " + (msg.reason_code || "UNKNOWN"), "fail");
        } else if (msg.type === "COMMAND_DONE") {
          pendingTaskByCommandRef.current.delete(cmdId);
          addStep("DONE", "Task completed", "ok");
        }
      }
      if (msg.type === "DEVICE_REGISTRY") {
        pendingRegistryRef.current = msg.devices ?? [];
        if (registryDebounceRef.current) {
          window.clearTimeout(registryDebounceRef.current);
        }
        registryDebounceRef.current = window.setTimeout(() => {
          registryDebounceRef.current = null;
          const next = pendingRegistryRef.current ?? [];
          setRegistry(next);
          const online = new Set(
            next.filter((d) => d.status === "online").map((d) => d.device_id),
          );
          setSelectedDevices((prev) => prev.filter((id) => online.has(id)));
        }, REGISTRY_DEBOUNCE_MS);
      }
    });
    const completedOutputTimers = completedOutputTimersRef.current;

    return () => {
      window.clearTimeout(loadId);
      unsubscribe();
      completedOutputTimers.forEach((timerId) => {
        window.clearTimeout(timerId);
      });
      completedOutputTimers.clear();
      if (registryDebounceRef.current) {
        window.clearTimeout(registryDebounceRef.current);
      }
      disconnectFrontendSocket();
    };
  }, [loadTasks, pushCompletedOutput]);

  useEffect(() => {
    if (connectionStatus !== "connected") {
      return undefined;
    }
    let cancelled = false;
    const probe = () => {
      measureWsLatency()
        .then((ms) => {
          if (!cancelled) {
            setWsRttMs(ms);
          }
        })
        .catch(() => {
          if (!cancelled) {
            setWsRttMs(null);
          }
        });
    };
    probe();
    const intervalId = window.setInterval(probe, 15_000);
    return () => {
      cancelled = true;
      window.clearInterval(intervalId);
    };
  }, [connectionStatus]);

  function handleLogout() {
    clearToken();
    disconnectFrontendSocket();
    // Using assign for a clean state wipe on logout
    window.location.assign("/login");
  }

  async function handleDeleteTask(taskId) {
    try {
      await deleteTask(taskId);
      await loadTasks();
    } catch (err) {
      console.error("Failed to delete task:", err);
    }
  }

  function validateForm() {
    const errors = {};
    if (!taskName.trim()) {
      errors.taskName = "Task name is required";
    }
    if (NEEDS_QUERY.has(actionType) && !searchQuery.trim()) {
      errors.searchQuery = "Search query is required for this action";
    }
    const skip = parseFloat(skipProbability);
    if (skipProbability !== "" && (isNaN(skip) || skip < 0 || skip > 1)) {
      errors.skipProbability = "Must be between 0 and 1";
    }
    setFormErrors(errors);
    return Object.keys(errors).length === 0;
  }

  async function handleCreateTask(e) {
    e.preventDefault();
    if (!validateForm()) return;
    const actionParams = {};
    if (playDuration !== "") actionParams.play_duration = Number(playDuration);
    if (skipProbability !== "") actionParams.skip_probability = Number(skipProbability);
    if (dailyLimit !== "") actionParams.daily_limit = Number(dailyLimit);
    if (hourlyLimit !== "") actionParams.hourly_limit = Number(hourlyLimit);
    try {
      await createTask({
        task_name: taskName.trim(),
        action_type: actionType,
        search_query: searchQuery.trim(),
        action_params: {
          ...actionParams,
          search_type: searchType,
          artist_mode: searchType === "ARTIST" ? artistMode : undefined,
          follow_artist: searchType === "ARTIST" ? followArtist : false,
          like_song: searchType === "SONG" ? likeSong : false,
        },
      });
      setTaskName("");
      setSearchQuery("");
      setPlayDuration("30");
      setSkipProbability("0.1");
      setDailyLimit("");
      setHourlyLimit("");
      setFormErrors({});
      await loadTasks();
    } catch {
      /* optional toast */
    }
  }

  async function handleRunNow(taskId) {
    if (selectedDevices.length !== 1) {
      return;
    }
    const deviceId = selectedDevices[0];
    setRunFeedback((prev) => ({
      ...prev,
      [taskId]: {
        state: "sending",
        steps: [
          {
            id: "init",
            type: "START",
            text: "Sending command to backend...",
            time: new Date().toLocaleTimeString([], { hour: "2-digit", minute: "2-digit", second: "2-digit" }),
          },
        ],
      },
    }));
    try {
      const { data } = await sendRunCommand(taskId, deviceId);
      const commandId = data.command_id;
      if (commandId) {
        pendingTaskByCommandRef.current.set(commandId, taskId);
      }
      setRunFeedback((prev) => {
        const current = prev[taskId] || { steps: [] };
        return {
          ...prev,
          [taskId]: {
            ...current,
            state: "running",
            steps: [
              ...current.steps,
              {
                id: "sent",
                type: "OK",
                text: "Received by backend. Waiting for phone...",
                time: new Date().toLocaleTimeString([], { hour: "2-digit", minute: "2-digit", second: "2-digit" }),
              },
            ],
          },
        };
      });
    } catch (err) {
      const detail = err?.response?.data?.detail;
      const reason = typeof detail === "object" && detail ? detail.reason : undefined;
      const detailStr =
        reason === "DEVICE_OFFLINE"
          ? "Device offline (APK not connected to backend)."
          : typeof detail === "string"
            ? detail
            : typeof detail === "object" && detail?.reason
              ? String(detail.reason)
              : err?.message || "Request failed";
      setRunFeedback((prev) => {
        const current = prev[taskId] || { steps: [] };
        return {
          ...prev,
          [taskId]: {
            ...current,
            state: "fail",
            steps: [
              ...current.steps,
              {
                id: "err-" + Date.now(),
                type: "FAIL",
                text: detailStr,
                time: new Date().toLocaleTimeString([], { hour: "2-digit", minute: "2-digit", second: "2-digit" }),
              },
            ],
          },
        };
      });
    }
  }

  const liveLabel =
    connectionStatus === "connected"
      ? "Live updates connected"
      : connectionStatus === "reconnecting"
        ? "Reconnecting to live channel…"
        : connectionStatus === "connecting"
          ? "Connecting to live channel…"
          : "Disconnected from live updates";

  const rttSuffix =
    connectionStatus === "connected"
      ? wsRttMs != null
        ? ` · ${wsRttMs} ms RTT`
        : " · measuring latency…"
      : "";

  const showDeviceSkeleton =
    registry.length === 0 &&
    (connectionStatus === "connecting" || connectionStatus === "reconnecting");

  return (
    <main className={styles.shell}>
      <div className={styles.inner}>
        <header className={styles.header}>
          <div className={styles.titleBlock}>
            <h1 className={styles.title}>Spotify Remote</h1>
            <div className={styles.liveRow} role="status">
              <span className={styles.liveDot} data-state={connectionStatus} aria-hidden />
              <span>{liveLabel}</span>
              <span className={styles.liveMeta}>{rttSuffix}</span>
            </div>
          </div>
          <button
            type="button"
            className={styles.logout}
            onClick={handleLogout}
          >
            Log out
          </button>
        </header>

        <div className={styles.grid}>
          <section className={styles.card}>
            <div className={styles.cardGlow} aria-hidden />
            <h2 className={styles.cardTitle}>Devices</h2>
            <p className={styles.hint}>
              Select one online device. Tasks use it for &quot;Run now&quot; commands.
            </p>
            <DeviceSelector
              devices={registry}
              selectedDevices={selectedDevices}
              onSelectionChange={setSelectedDevices}
              showSkeleton={showDeviceSkeleton}
            />
          </section>

          <section className={styles.card}>
            <div className={styles.cardGlow} aria-hidden />
            <h2 className={styles.cardTitle}>Tasks</h2>
            <p className={styles.hint}>
              Run a saved task on the selected device. Progress streams in over the WebSocket.
            </p>

            {tasksLoading ? (
              <div className={styles.taskList}>
                <div className={styles.skeletonTask} aria-hidden />
                <div className={styles.skeletonTask} aria-hidden />
                <div className={styles.skeletonTask} aria-hidden />
              </div>
            ) : tasks.length === 0 ? (
              <p className={styles.emptyTasks}>No tasks yet. Create one below.</p>
            ) : (
              <div className={styles.taskList}>
                {tasks.map((t) => {
                  const fb = runFeedback[t.id];
                  const likeish = /like/i.test(String(t.action_type || ""));
                  return (
                    <article key={t.id} className={styles.taskCard}>
                      <div className={styles.taskIconCol}>
                        <div className={styles.miniIcon} aria-hidden>
                          <IconPlay />
                        </div>
                        <div className={styles.miniIconMuted} aria-hidden>
                          {likeish ? <IconHeart /> : <IconLike />}
                        </div>
                      </div>
                      <div className={styles.taskBody}>
                        <div className={styles.taskTitle}>{t.task_name}</div>
                        <div className={styles.taskMeta}>
                          <span className={styles.actionBadge}>{t.action_type}</span>
                          <span className={styles.taskTime}>
                            {new Date(t.created_at).toLocaleDateString("en-US", { month: "short", day: "numeric", year: "numeric" })}
                          </span>
                        </div>
                        <div className={styles.taskSub}>{subtitleForAction(t.action_type)}</div>
                      </div>
                      <div className={styles.taskActions}>
                        <div className={styles.taskButtons}>
                          <button
                            type="button"
                            className={styles.runBtn}
                            disabled={selectedDevices.length !== 1 || fb?.state === "running" || fb?.state === "sending"}
                            onClick={() => handleRunNow(t.id)}
                          >
                            {fb?.state === "running" || fb?.state === "sending" ? "Running..." : "Run now"}
                          </button>
                          <button
                            type="button"
                            className={styles.deleteBtn}
                            disabled={fb?.state === "running" || fb?.state === "sending"}
                            onClick={() => handleDeleteTask(t.id)}
                            title="Delete task"
                          >
                            <IconTrash />
                          </button>
                        </div>
                        <TaskTimeline feedback={fb} />
                      </div>
                    </article>
                  );
                })}
              </div>
            )}

            {completedOutputs.length > 0 ? (
              <div className={styles.outputArea}>
                <p className={styles.outputTitle}>Recent successful runs (auto clears in 1 min)</p>
                <div className={styles.outputList}>
                  {completedOutputs.map((entry) => (
                    <article key={entry.id} className={styles.outputCard}>
                      <div className={styles.outputTask}>{entry.taskName}</div>
                      <div className={styles.outputText}>{entry.text}</div>
                    </article>
                  ))}
                </div>
              </div>
            ) : null}

            <div className={styles.newTask}>
              <h3 className={styles.newTaskTitle}>New task</h3>
              <form onSubmit={handleCreateTask}>

                {/* Row 1: Task Name + Action Type */}
                <div className={styles.formGrid}>
                  <div className={styles.floatWrap}>
                    <input
                      id="task-name"
                      className={`${styles.floatInput}${formErrors.taskName ? " " + styles.inputError : ""}`}
                      placeholder=" "
                      value={taskName}
                      onChange={(e) => setTaskName(e.target.value)}
                      autoComplete="off"
                    />
                    <label className={styles.floatLabel} htmlFor="task-name">Task name</label>
                    {formErrors.taskName && <span className={styles.fieldError}>{formErrors.taskName}</span>}
                  </div>
                  <div className={styles.selectWrap}>
                    <label className={styles.selectLabel} htmlFor="task-action">Action type</label>
                    <select
                      id="task-action"
                      className={styles.selectNative}
                      value={actionType}
                      onChange={(e) => { setActionType(e.target.value); setFormErrors({}); }}
                    >
                      <option value="LIKE_CURRENT_TRACK">Like Current Track</option>
                      <option value="SEARCH_AND_PLAY">Search and Play</option>
                      <option value="PLAY_ALBUM">Play Album</option>
                      <option value="OPEN_SEARCH">Open Search Page</option>
                      <option value="FOLLOW_PLAYLIST">Follow Playlist</option>
                      <option value="SAVE_TO_LIBRARY">Save to Library</option>
                      <option value="SKIP_TRACK">Skip Track</option>
                      <option value="ADD_TO_PLAYLIST">Add to Playlist</option>
                      <option value="CREATE_PLAYLIST">Create Playlist</option>
                    </select>
                    <span className={styles.selectArrow} aria-hidden />
                  </div>
                </div>

                {/* Row 2: Search Query (conditional) + Play Duration */}
                <div className={styles.formGrid}>
                  {NEEDS_QUERY.has(actionType) ? (
                    <div className={styles.floatWrap}>
                      <input
                        id="search-query"
                        className={`${styles.floatInput}${formErrors.searchQuery ? " " + styles.inputError : ""}`}
                        placeholder=" "
                        value={searchQuery}
                        onChange={(e) => setSearchQuery(e.target.value)}
                        autoComplete="off"
                      />
                      <label className={styles.floatLabel} htmlFor="search-query">Search query</label>
                      {formErrors.searchQuery && <span className={styles.fieldError}>{formErrors.searchQuery}</span>}
                    </div>
                  ) : <div />}
                  <div className={styles.floatWrap}>
                    <input
                      id="play-duration"
                      type="number"
                      min="1"
                      className={styles.floatInput}
                      placeholder=" "
                      value={playDuration}
                      onChange={(e) => setPlayDuration(e.target.value)}
                    />
                    <label className={styles.floatLabel} htmlFor="play-duration">Play duration (sec)</label>
                  </div>
                </div>

                {/* Row 2.5: Search Type & Artist Mode (Dynamic) */}
                {actionType === "SEARCH_AND_PLAY" && (
                  <div className={styles.dynamicOptions}>
                    <div className={styles.optionGroup}>
                      <span className={styles.optionLabel}>Search Type:</span>
                      <div className={styles.checkboxRow}>
                        {["SONG", "ARTIST", "PLAYLIST"].map((t) => (
                          <label key={t} className={styles.checkWrap}>
                            <input
                              type="radio"
                              name="searchType"
                              checked={searchType === t}
                              onChange={() => setSearchType(t)}
                            />
                            {t.charAt(0) + t.slice(1).toLowerCase()}
                          </label>
                        ))}
                      </div>
                    </div>

                    {/* Integrated Like Toggle for Songs */}
                    {searchType === "SONG" && (
                      <div className={styles.optionGroup}>
                        <div style={{ marginTop: '4px' }}>
                          <label className={styles.checkWrap}>
                            <input
                              type="checkbox"
                              checked={likeSong}
                              onChange={(e) => setLikeSong(e.target.checked)}
                            />
                            <span style={{ color: likeSong ? '#22c55e' : 'inherit' }}>
                              Like Song after playing
                            </span>
                          </label>
                        </div>
                      </div>
                    )}

                    {searchType === "ARTIST" && (
                      <div className={styles.optionGroup}>
                        <span className={styles.optionLabel}>Artist Mode:</span>
                        <div className={styles.checkboxRow}>
                          {["CATALOG", "THIS_IS", "RADIO"].map((m) => (
                            <label key={m} className={styles.checkWrap}>
                              <input
                                type="radio"
                                name="artistMode"
                                checked={artistMode === m}
                                onChange={() => setArtistMode(m)}
                              />
                              {m.replace("_", " ")}
                            </label>
                          ))}
                        </div>

                        {/* Integrated Follow Toggle */}
                        <div style={{ marginTop: '12px' }}>
                          <label className={styles.checkWrap}>
                            <input
                              type="checkbox"
                              checked={followArtist}
                              onChange={(e) => setFollowArtist(e.target.checked)}
                            />
                            <span style={{ color: followArtist ? '#22c55e' : 'inherit' }}>
                              Follow Artist
                            </span>
                          </label>
                        </div>
                      </div>
                    )}
                  </div>
                )}

                {/* Row 3: Skip Probability + Daily Limit */}
                <div className={styles.formGrid}>
                  <div className={styles.floatWrap}>
                    <input
                      id="skip-prob"
                      type="number"
                      min="0" max="1" step="0.01"
                      className={`${styles.floatInput}${formErrors.skipProbability ? " " + styles.inputError : ""}`}
                      placeholder=" "
                      value={skipProbability}
                      onChange={(e) => setSkipProbability(e.target.value)}
                    />
                    <label className={styles.floatLabel} htmlFor="skip-prob">Skip probability (0–1)</label>
                    {formErrors.skipProbability && <span className={styles.fieldError}>{formErrors.skipProbability}</span>}
                  </div>
                  <div className={styles.floatWrap}>
                    <input
                      id="daily-limit"
                      type="number"
                      min="1"
                      className={styles.floatInput}
                      placeholder=" "
                      value={dailyLimit}
                      onChange={(e) => setDailyLimit(e.target.value)}
                    />
                    <label className={styles.floatLabel} htmlFor="daily-limit">Daily limit (songs)</label>
                  </div>
                </div>

                {/* Row 4: Hourly Limit */}
                <div className={styles.formGrid}>
                  <div className={styles.floatWrap}>
                    <input
                      id="hourly-limit"
                      type="number"
                      min="1"
                      className={styles.floatInput}
                      placeholder=" "
                      value={hourlyLimit}
                      onChange={(e) => setHourlyLimit(e.target.value)}
                    />
                    <label className={styles.floatLabel} htmlFor="hourly-limit">Hourly limit (songs)</label>
                  </div>
                  <div />
                </div>

                <button type="submit" className={styles.saveBtn}>
                  Save task
                </button>
              </form>
            </div>
          </section>
        </div>
      </div>

      <div className={styles.ambient} aria-hidden>
        <div className={styles.waveform} />
        <div className={`${styles.blob} ${styles.blob1}`} />
        <div className={`${styles.blob} ${styles.blob2}`} />
      </div>
    </main>
  );
}
