import React from 'react';
import { Cpu, Moon, RefreshCw, Sun } from 'lucide-react';
import { StatusBadge } from './StatusBadge';

export function TopBar({
  cluster,
  connected,
  theme,
  onToggleTheme,
  onManualRefresh,
}) {
  const readyWorkers = cluster?.readyWorkers ?? 0;
  const totalWorkers = cluster?.totalWorkers ?? 0;
  const runningWorkers = cluster?.runningWorkers ?? 0;
  const policy = cluster?.policy || '—';

  return (
    <div className="topbar">
      <div className="topbar-brand">
        <div className="brand-logo" aria-hidden="true">
          <Cpu size={18} />
        </div>
        <div>
          <h1 className="brand-title">PBL4: Hệ điều hành &amp; Mạng máy tính</h1>
          <div style={{ display: 'flex', alignItems: 'center', gap: 8, marginTop: 2 }}>
            <StatusBadge
              status={connected ? 'CONNECTED' : 'DISCONNECTED'}
              label={connected ? 'Đang kết nối' : 'Mất kết nối Master'}
            />
          </div>
        </div>
      </div>

      <div className="topbar-kpis" aria-label="Chỉ số nhanh của cụm">
        <div className="kpi-pill">
          <span>Worker sẵn sàng:</span>
          <strong className="mono">
            {readyWorkers} / {totalWorkers}
          </strong>
        </div>
        <div className="kpi-pill">
          <span>Đang chạy:</span>
          <strong className="mono">{runningWorkers}</strong>
        </div>
        <div className="kpi-pill">
          <span>Chính sách:</span>
          <strong className="mono">{policy}</strong>
        </div>
      </div>

      <div className="topbar-controls">
        <button
          type="button"
          className="btn btn-sm"
          onClick={onManualRefresh}
          title="Làm mới dữ liệu ngay"
          aria-label="Làm mới dữ liệu ngay"
        >
          <RefreshCw size={14} />
        </button>

        <button
          type="button"
          className="btn btn-sm"
          onClick={onToggleTheme}
          aria-label={theme === 'dark' ? 'Chuyển sang chế độ Sáng' : 'Chuyển sang chế độ Tối'}
        >
          {theme === 'dark' ? <Sun size={14} /> : <Moon size={14} />}
          <span>{theme === 'dark' ? 'Chế độ Sáng' : 'Chế độ Tối'}</span>
        </button>
      </div>
    </div>
  );
}
