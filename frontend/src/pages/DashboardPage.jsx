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

function subtitleForAction(actionType) {
  if (!actionType) {
    return "Custom action";
  }
  const t = String(actionType);
  if (/like/i.test(t)) {
    return "Like current track on Spotify";
  }
  if (/play/i.test(t)) {
    return "Playback control";
  }
  return t.replace(/_/g, " ");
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
  const [taskName, setTaskName] = useState("Like current song");
  const [actionType, setActionType] = useState("spotify_like");
  const [runFeedback, setRunFeedback] = useState({});
  /** command_id from /send_command -> task id (for WS STEP_* updates). */
  const pendingTaskByCommandRef = useRef(new Map());
  const taskMetaByIdRef = useRef(new Map());
  const completedOutputTimersRef = useRef(new Map());
  const registryDebounceRef = useRef(null);
  const pendingRegistryRef = useRef(null);

  const pushCompletedOutput = useCallback((taskId, taskName, text) => {
    const outputId = `${taskId}-${Date.now()}`;
    setCompletedOutputs((prev) => [
      {
        id: outputId,
        taskId,
        taskName,
        text,
        createdAt: Date.now(),
      },
      ...prev,
    ]);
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
        if (msg.type === "STEP_STARTED") {
          setRunFeedback((prev) => ({
            ...prev,
            [taskId]: { state: "running", text: "Executing on phone…" },
          }));
        } else if (msg.type === "STEP_OK") {
          const taskName = taskMetaByIdRef.current.get(taskId)?.task_name || `Task ${taskId}`;
          const name = msg.track_name || "current track";
          const text =
            msg.like_state === "already_liked" || msg.already_liked
              ? `Already liked: ${name}`
              : `Liked: ${name}`;
          pushCompletedOutput(taskId, taskName, text);
          setTasks((prevTasks) => prevTasks.filter((task) => task.id !== taskId));
          setRunFeedback((prev) => ({
            ...prev,
            [taskId]: { state: "ok", text },
          }));
        } else if (msg.type === "STEP_FAILED") {
          setRunFeedback((prev) => ({
            ...prev,
            [taskId]: {
              state: "fail",
              text: `Failed: ${msg.reason_code || "UNKNOWN"}`,
            },
          }));
        } else if (msg.type === "COMMAND_DONE") {
          pendingTaskByCommandRef.current.delete(cmdId);
          setRunFeedback((prev) => {
            const cur = prev[taskId];
            if (cur?.state === "fail") {
              return prev;
            }
            return {
              ...prev,
              [taskId]: {
                state: "ok",
                text:
                  cur?.text?.startsWith("Liked") || cur?.text?.startsWith("Already")
                    ? cur.text
                    : "Finished.",
              },
            };
          });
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

  async function handleCreateTask(e) {
    e.preventDefault();
    try {
      await createTask({
        task_name: taskName.trim() || "Untitled",
        action_type: actionType,
        search_query: "",
        action_params: {},
      });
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
      [taskId]: { state: "sending", text: "Sending…" },
    }));
    try {
      const { data } = await sendRunCommand(taskId, deviceId);
      const commandId = data.command_id;
      if (commandId) {
        pendingTaskByCommandRef.current.set(commandId, taskId);
      }
      setRunFeedback((prev) => ({
        ...prev,
        [taskId]: {
          state: "running",
          text: `Run ${data.run_id?.slice(0, 8) ?? ""}… — waiting for phone…`,
          commandId,
        },
      }));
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
      setRunFeedback((prev) => ({
        ...prev,
        [taskId]: {
          state: "fail",
          text: `${labelForDevice(deviceId)}: ${detailStr}`,
        },
      }));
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
                        <div className={styles.taskSub}>{subtitleForAction(t.action_type)}</div>
                      </div>
                      <div className={styles.taskActions}>
                        <div className={styles.taskButtons}>
                          <button
                            type="button"
                            className={styles.runBtn}
                            disabled={selectedDevices.length !== 1}
                            onClick={() => handleRunNow(t.id)}
                          >
                            Run now
                          </button>
                          <button
                            type="button"
                            className={styles.deleteBtn}
                            onClick={() => handleDeleteTask(t.id)}
                            title="Delete task"
                          >
                            <IconTrash />
                          </button>
                        </div>
                        {fb ? (
                          <p
                            className={
                              fb.state === "fail"
                                ? styles.feedbackFail
                                : fb.state === "ok"
                                  ? styles.feedbackOk
                                  : styles.feedbackMuted
                            }
                          >
                            {fb.text}
                          </p>
                        ) : null}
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
                <div className={styles.floatWrap}>
                  <input
                    id="task-name"
                    className={styles.floatInput}
                    placeholder=" "
                    value={taskName}
                    onChange={(e) => setTaskName(e.target.value)}
                    autoComplete="off"
                  />
                  <label className={styles.floatLabel} htmlFor="task-name">
                    Task name
                  </label>
                </div>
                <div className={styles.selectWrap}>
                  <label className={styles.selectLabel} htmlFor="task-action">
                    Action
                  </label>
                  <select
                    id="task-action"
                    className={styles.selectNative}
                    value={actionType}
                    onChange={(e) => setActionType(e.target.value)}
                  >
                    <option value="spotify_like">Like current song (Spotify)</option>
                    <option value="LIKE_CURRENT_SONG">LIKE_CURRENT_SONG (raw)</option>
                  </select>
                  <span className={styles.selectArrow} aria-hidden />
                </div>
                <button
                  type="submit"
                  className={styles.saveBtn}
                >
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
