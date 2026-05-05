import { useState } from "react";

import { getDevices } from "../api/client";
import { requestDeviceRegistry } from "../api/socket";

import styles from "./DeviceSelector.module.css";

function IconPhone() {
  return (
    <svg width="22" height="22" viewBox="0 0 24 24" fill="none" aria-hidden="true">
      <rect x="7" y="3" width="10" height="18" rx="2.5" stroke="currentColor" strokeWidth="1.75" />
      <path d="M10 18h4" stroke="currentColor" strokeWidth="1.75" strokeLinecap="round" />
    </svg>
  );
}

function IconRefresh({ spinning }) {
  return (
    <svg
      className={`${styles.refreshIcon} ${spinning ? styles.spinning : ""}`}
      viewBox="0 0 24 24"
      fill="none"
      aria-hidden="true"
    >
      <path
        d="M23 4v6h-6M1 20v-6h6M3.51 9a9 9 0 0 1 14.85-3.36L23 10M1 14l4.64 4.36A9 9 0 0 0 20.49 15"
        stroke="currentColor"
        strokeWidth="1.75"
        strokeLinecap="round"
        strokeLinejoin="round"
      />
    </svg>
  );
}

function IconCheck() {
  return (
    <svg width="14" height="14" viewBox="0 0 24 24" fill="none" aria-hidden="true">
      <path d="M5 12l5 5L20 7" stroke="currentColor" strokeWidth="2.2" strokeLinecap="round" strokeLinejoin="round" />
    </svg>
  );
}

/**
 * Single-select UX: tap a device card to select it for "Run now". Tap again to clear.
 */
function DeviceSelector({
  devices = [],
  selectedDevices = [],
  onSelectionChange,
  showSkeleton = false,
}) {
  const [loading, setLoading] = useState(false);

  const hasDevices = devices.length > 0;
  const onlineDevices = devices.filter((device) => device.status === "online");

  const handleCardClick = (deviceId, isOnline) => {
    if (!isOnline || loading) {
      return;
    }
    const isSelected = selectedDevices.includes(deviceId);
    if (isSelected && selectedDevices.length === 1) {
      onSelectionChange([]);
    } else {
      onSelectionChange([deviceId]);
    }
  };

  const handleRefresh = async () => {
    setLoading(true);
    try {
      try {
        requestDeviceRegistry();
      } catch {
        await getDevices();
      }
    } finally {
      setLoading(false);
    }
  };

  return (
    <div className={styles.root}>
      <div className={styles.toolbar}>
        <span className={styles.toolbarLabel}>Your devices</span>
        <button
          type="button"
          className={styles.refreshBtn}
          onClick={handleRefresh}
          disabled={loading}
          aria-busy={loading}
        >
          <IconRefresh spinning={loading} />
          {loading ? "Refreshing…" : "Refresh"}
        </button>
      </div>

      <div className={styles.list} role="list">
        {showSkeleton && !hasDevices ? (
          <>
            <div className={styles.skeletonCard} aria-hidden />
            <div className={styles.skeletonCard} aria-hidden />
            <div className={styles.skeletonCard} aria-hidden />
          </>
        ) : hasDevices ? (
          devices.map((device) => {
            const id = device.device_id;
            const isOnline = device.status === "online";
            const selected = selectedDevices.includes(id);
            return (
              <button
                key={id}
                type="button"
                role="listitem"
                disabled={!isOnline || loading}
                className={[
                  styles.deviceCard,
                  selected ? styles.deviceCardSelected : "",
                  !isOnline ? styles.deviceCardOffline : "",
                ]
                  .filter(Boolean)
                  .join(" ")}
                onClick={() => handleCardClick(id, isOnline)}
                aria-pressed={selected}
                aria-label={`${device.label || id}, ${isOnline ? "online" : "offline"}`}
              >
                <div className={styles.inner}>
                  <div className={styles.phoneIcon}>
                    <IconPhone />
                  </div>
                  <div className={styles.body}>
                    <div className={styles.titleRow}>
                      <div className={styles.name}>{device.label || id}</div>
                      <div className={styles.check} aria-hidden>
                        {selected ? <IconCheck /> : null}
                      </div>
                    </div>
                    <div className={styles.meta}>{id}</div>
                    <div className={styles.statusRow}>
                      <span
                        className={`${styles.statusDot} ${isOnline ? styles.statusOnline : styles.statusOffline}`}
                        aria-hidden
                      />
                      <span
                        className={`${styles.statusLabel} ${isOnline ? styles.statusLabelOnline : styles.statusLabelOffline}`}
                      >
                        {isOnline ? "Online" : "Offline"}
                      </span>
                    </div>
                  </div>
                </div>
              </button>
            );
          })
        ) : (
          <div className={styles.empty}>No devices in the registry yet. Connect a phone and open the bot app.</div>
        )}
      </div>

      <div className={styles.footer}>
        {selectedDevices.length === 1
          ? `1 device selected for tasks`
          : `${selectedDevices.length} selected · ${onlineDevices.length} online`}
      </div>
    </div>
  );
}

export default DeviceSelector;
