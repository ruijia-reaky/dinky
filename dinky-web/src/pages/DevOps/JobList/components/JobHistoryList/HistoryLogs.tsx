/*
 *
 *  Licensed to the Apache Software Foundation (ASF) under one or more
 *  contributor license agreements.  See the NOTICE file distributed with
 *  this work for additional information regarding copyright ownership.
 *  The ASF licenses this file to You under the Apache License, Version 2.0
 *  (the "License"); you may not use this file except in compliance with
 *  the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 *
 */

import { getData } from '@/services/api';
import { API_CONSTANTS } from '@/services/endpoints';
import { l } from '@/utils/intl';
import {
  Alert,
  Button,
  Checkbox,
  Descriptions,
  Drawer,
  Input,
  Segmented,
  Select,
  Space,
  Table,
  Tabs,
  Tag,
  Typography,
  message,
  theme
} from 'antd';
import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';

import {
  ArrowLeftOutlined,
  CloseOutlined,
  DownloadOutlined,
  FileTextOutlined,
  FullscreenExitOutlined,
  FullscreenOutlined,
  LeftOutlined,
  ReloadOutlined,
  RightOutlined,
  SearchOutlined
} from '@ant-design/icons';
import styles from './HistoryLogs.less';
import LogReader from './LogReader';

type LogFile = {
  fileId?: string;
  name: string;
  size: number;
  modified: number;
  runId?: string;
  runStarted?: number;
};
type LogPod = {
  id: number;
  role: string;
  nodeName: string;
  hostIp?: string;
  podName: string;
  podUid: string;
  hostLogDir: string;
  storageMode?: 'AGENT' | 'NFS';
  files: LogFile[];
  accessStatus: string;
  lifecycleJson?: string;
  lastSeen?: string;
};

const byteText = (n: number) => {
  if (!Number.isFinite(n) || n < 0) return '—';
  if (n < 1024) return `${n} B`;
  const units = ['B', 'KiB', 'MiB', 'GiB', 'TiB', 'PiB'];
  const unit = Math.min(Math.floor(Math.log2(n) / 10), units.length - 1);
  return `${(n / 1024 ** unit).toFixed(2)} ${units[unit]}`;
};
type Exit = {
  exitCode?: number;
  reason?: string;
  signal?: number;
  message?: string;
  startedAt?: string;
  finishedAt?: string;
};
type Lifecycle = {
  reason?: string;
  present?: boolean;
  deleting?: boolean;
  phase?: string;
  runHistory?: Record<
    string,
    { status: string; exitCode?: number; reason?: string; finishedAt?: string }
  >;
  initContainers?: {
    name: string;
    state?: {
      waiting?: { reason?: string; message?: string };
      terminated?: { exitCode?: number; reason?: string; message?: string };
    };
  }[];
  containers?: {
    name: string;
    restartCount?: number;
    state?: {
      running?: { startedAt?: string };
      waiting?: { reason?: string; message?: string };
      terminated?: Exit;
    };
    lastState?: { terminated?: Exit };
  }[];
};
const lifecycle = (pod: LogPod): Lifecycle => {
  try {
    return JSON.parse(pod.lifecycleJson ?? '{}') ?? {};
  } catch {
    return {};
  }
};
const podState = (pod: LogPod) => {
  const evidence = lifecycle(pod);
  const container = evidence.containers?.find((c) => c.name === 'flink-main-container');
  const ended = container?.state?.terminated;
  if (ended)
    return ended.exitCode === 0
      ? '正常退出'
      : `异常退出 (${ended.exitCode} / ${ended.reason ?? ''})`;
  if (evidence.phase === 'Failed') return '异常退出';
  if (evidence.phase === 'Succeeded') return '正常结束';
  if (evidence.present === false) return '历史 Pod（已移除）';
  if (evidence.deleting) return '正在退出';
  if (container?.state?.running) return '当前运行';
  return evidence.phase ?? '历史状态未知';
};
const runState = (pod: LogPod, file?: LogFile) => {
  if (!file?.runStarted) return '旧日志，批次未知';
  const evidence = lifecycle(pod);
  const candidates = Object.entries(evidence.runHistory ?? {})
    .filter(
      ([start, run]) =>
        Date.parse(start) <= file.runStarted! &&
        (!run.finishedAt || file.runStarted! <= Date.parse(run.finishedAt))
    )
    .sort(([a], [b]) => Date.parse(b) - Date.parse(a));
  const run = candidates[0]?.[1];
  if (run?.status === 'TERMINATED')
    return run.exitCode === 0 ? '正常退出' : `异常退出 (${run.exitCode} / ${run.reason ?? ''})`;
  const container = evidence.containers?.find((c) => c.name === 'flink-main-container');
  const currentStart = Date.parse(container?.state?.running?.startedAt ?? '');
  if (evidence.present && !evidence.deleting && file.runStarted >= currentStart) return '本次运行';
  return '历史运行（退出未知）';
};
const runNumber = (pod: LogPod, file?: LogFile) => {
  const runs = [
    ...new Set((pod.files ?? []).map((f) => f.runStarted).filter((time): time is number => !!time))
  ].sort((a, b) => a - b);
  return file?.runStarted ? runs.indexOf(file.runStarted) + 1 : undefined;
};
const fileState = (_pod: LogPod, file?: LogFile) => {
  if (!file) return '-';
  if (/\.(log|out)[.-].+$/.test(file.name)) return '批次内轮转文件';
  return file.name.endsWith('.out') ? '标准输出' : '主日志';
};

type LogRow = { pod: LogPod; file?: LogFile };
type FileRow = { pod: LogPod; file: LogFile };
const rowId = ({ pod, file }: LogRow) =>
  JSON.stringify([pod.id, file?.name, file?.fileId ?? file?.runId]);
const readable = (row: LogRow): row is FileRow =>
  !!row.file && row.pod.accessStatus === 'AVAILABLE';
const unreachable = (pod: LogPod) => ['UNAVAILABLE', 'ADDRESS_MISSING'].includes(pod.accessStatus);
const storage = (pod: LogPod) => (pod.storageMode === 'NFS' ? 'NFS' : 'Agent');
const readMode = (row: LogRow) => {
  if (readable(row)) return l('sys.logs.readable');
  if (row.pod.storageMode === 'NFS' && unreachable(row.pod)) return l('sys.logs.nfsOffline');
  return l(`devops.historyLogs.status.${row.pod.accessStatus}`);
};
const fileParams = (file: LogFile) => ({
  fileName: file.name,
  fileId: file.fileId || undefined
});
const downloadFile = ({ pod, file }: FileRow) => {
  const params = new URLSearchParams();
  Object.entries(fileParams(file)).forEach(([k, v]) => {
    if (v) params.set(k, v);
  });
  const link = document.createElement('a');
  link.download = file.name;
  link.href = `${API_CONSTANTS.JOB_LOG_FILES}/${pod.id}/download?${params.toString()}`;
  link.click();
};

const exitDetails = (exit?: Exit) => {
  if (!exit) return '无已采集证据';
  const color = exit.exitCode === 0 ? 'success' : exit.exitCode == null ? 'default' : 'error';
  return (
    <Space direction='vertical' size={2}>
      <Space wrap>
        <Tag color={color}>退出码 {exit.exitCode ?? '未知'}</Tag>
        {exit.reason}
        {!!exit.signal && <Tag>信号 {exit.signal}</Tag>}
      </Space>
      {exit.startedAt && <span>启动于 {new Date(exit.startedAt).toLocaleString()}</span>}
      {exit.finishedAt && <span>退出于 {new Date(exit.finishedAt).toLocaleString()}</span>}
      {exit.message && (
        <Typography.Paragraph
          style={{ margin: 0, whiteSpace: 'pre-wrap' }}
          ellipsis={{ rows: 3, expandable: true }}
        >
          {exit.message}
        </Typography.Paragraph>
      )}
    </Space>
  );
};

const batchLimit = 500 * 1024 * 1024;
const downloadBatch = async (files: FileRow[], instanceId: number) => {
  // TenantInterceptor reads both dinky-token and tenantId from same-origin cookies.
  const response = await fetch(`${API_CONSTANTS.JOB_LOG_FILES}/batch`, {
    method: 'POST',
    credentials: 'same-origin',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(
      files.map(({ pod, file }) => ({
        id: pod.id,
        ...fileParams(file)
      }))
    )
  });
  if (response.status === 401 || response.status === 403 || response.redirected)
    throw new Error('AUTH');
  if (response.status === 413) throw new Error('TOO_LARGE');
  const kind = response.headers.get('Content-Type') ?? '';
  if (!response.ok || !/application\/(zip|x-zip-compressed|octet-stream)/i.test(kind)) {
    throw new Error('ZIP unavailable');
  }
  const href = URL.createObjectURL(await response.blob());
  const link = document.createElement('a');
  link.download = `flink-logs-${instanceId}.zip`;
  link.href = href;
  link.click();
  window.setTimeout(() => URL.revokeObjectURL(href), 60000);
};

type Tab = 'preview' | 'details';
type Viewer = { rows: LogRow[]; index: number; tab: Tab };
type ColumnFilters = Record<string, (React.Key | boolean)[] | null>;
const tableFilters: Record<string, (row: LogRow, value: string) => boolean> = {
  role: (row, value) => row.pod.role === value,
  storage: (row, value) => storage(row.pod) === value,
  state: (row, value) => runState(row.pod, row.file).includes(value),
  kind: (row, value) => fileState(row.pod, row.file) === value
};

const HistoryLogs = ({ instanceId, onClose }: { instanceId: number; onClose: () => void }) => {
  const [visible, setVisible] = useState(true);
  const [wide, setWide] = useState(false);
  const [viewer, setViewer] = useState<Viewer>();
  const [page, setPage] = useState(1);
  const [filters, setFilters] = useState<ColumnFilters>({});
  const [order, setOrder] = useState<'ascend' | 'descend' | null>('descend');
  const trigger = useRef<HTMLElement | null>(null);
  const list = useRef<HTMLElement>(null);
  const backButton = useRef<HTMLButtonElement>(null);
  const { token } = theme.useToken();
  const inspecting = !!viewer;
  useLayoutEffect(() => {
    if (inspecting) backButton.current?.focus({ preventScroll: true });
    else if (trigger.current) {
      trigger.current.focus({ preventScroll: true });
      trigger.current = null;
    }
  }, [inspecting]);

  const [pods, setPods] = useState<LogPod[]>([]);
  const [loading, setLoading] = useState(false);
  const [failed, setFailed] = useState(false);
  const [autoRefresh, setAutoRefresh] = useState(true);
  const [refreshedAt, setRefreshedAt] = useState<number>();
  const inFlight = useRef(false);

  const load = useCallback(
    async (silent = false) => {
      if (inFlight.current) return;
      inFlight.current = true;
      if (!silent) setLoading(true);
      setFailed(false);
      try {
        const response = await getData(API_CONSTANTS.JOB_LOG_FILES, { jobInstanceId: instanceId });
        if (!Array.isArray(response?.data)) throw new Error('Invalid log list');
        setPods(response.data);
        setRefreshedAt(Date.now());
      } catch {
        setFailed(true);
      } finally {
        if (!silent) setLoading(false);
        inFlight.current = false;
      }
    },
    [instanceId]
  );

  useEffect(() => {
    load();
  }, [load]);

  useEffect(() => {
    if (!autoRefresh || inspecting || !visible) return;
    const timer = window.setInterval(() => {
      if (!document.hidden) void load(true);
    }, 5000);
    return () => window.clearInterval(timer);
  }, [autoRefresh, load, inspecting, visible]);

  const rows: LogRow[] = pods.flatMap((pod) =>
    (pod.files?.length ? pod.files : [undefined]).map((file) => ({ pod, file }))
  );

  const [filter, setFilter] = useState('all');
  const [search, setSearch] = useState('');
  const [selectedKeys, setSelectedKeys] = useState<React.Key[]>([]);
  const [saving, setSaving] = useState(false);
  const selected = rows.filter(readable).filter((row) => selectedKeys.includes(rowId(row)));
  const sum = (list: FileRow[]) => list.reduce((n, { file }) => n + file.size, 0);
  const bytes = sum(selected);
  const overLimit = selected.length > 20 || bytes > batchLimit;
  const available = rows.filter(readable);
  const offline = pods.filter(unreachable).length;
  const query = search.trim().toLowerCase();
  const filtered = rows.filter((row) => {
    const { pod, file } = row;
    if (
      Object.entries(tableFilters).some(([key, test]) => {
        const values = filters[key];
        return values?.length && !values.some((value) => test(row, String(value)));
      })
    )
      return false;
    if (filter === 'readable' && !readable({ pod, file })) return false;
    if (filter === 'unreachable' && !unreachable(pod)) return false;
    if (
      filter === 'abnormal' &&
      !runState(pod, file).includes('异常退出') &&
      !podState(pod).includes('异常退出')
    )
      return false;
    return (
      !query ||
      [pod.podName, pod.hostIp, pod.nodeName, pod.podUid, file?.name, file?.runId].some((v) =>
        v?.toLowerCase().includes(query)
      )
    );
  });

  if (order) {
    const direction = order === 'ascend' ? 1 : -1;
    filtered.sort((a, b) => direction * ((a.file?.runStarted ?? 0) - (b.file?.runStarted ?? 0)));
  }

  const saveSelection = async () => {
    if (saving || !selected.length || overLimit) return;
    setSaving(true);
    try {
      await downloadBatch(selected, instanceId);
    } catch (e) {
      const code = e instanceof Error ? e.message : '';
      message.error(
        code === 'AUTH'
          ? '请检查登录状态与当前租户的访问权限。'
          : code === 'TOO_LARGE'
            ? '文件总量超过 500 MiB，请分批下载。'
            : '打包下载失败，请刷新列表确认文件仍然可读，并检查打包大小。'
      );
    } finally {
      setSaving(false);
    }
  };

  // Keep the order and file identities of the visible results even if an in-flight refresh finishes.
  const inspect = (row: LogRow, tab: Tab, origin: HTMLElement) => {
    trigger.current = origin;
    setViewer({ rows: filtered, index: filtered.indexOf(row), tab });
  };
  const dismiss = () => (viewer ? setViewer(undefined) : setVisible(false));
  const fullLabel = l(wide ? 'devops.historyLogs.restore' : 'devops.historyLogs.expand');

  return (
    <Drawer
      open={visible}
      width={wide ? '100vw' : 'min(1540px, 96vw)'}
      closable={false}
      styles={{
        body: { position: 'relative', padding: 0, overflow: 'hidden' },
        header: { padding: '12px 18px', flexWrap: 'wrap', gap: 6 }
      }}
      title={
        <div className={styles.title}>
          {viewer ? (
            <Button
              ref={backButton}
              type='text'
              aria-label={l('devops.historyLogs.back')}
              icon={<ArrowLeftOutlined />}
              onClick={dismiss}
            >
              {l('devops.historyLogs.back')}
            </Button>
          ) : (
            <FileTextOutlined style={{ color: token.colorPrimary }} />
          )}
          <span>
            {l('devops.historyLogs.title')} #{instanceId}
          </span>
        </div>
      }
      onClose={dismiss}
      afterOpenChange={(open) => {
        if (!open) onClose();
      }}
      extra={
        <Space size={4} wrap>
          {!viewer && (
            <Space wrap className={styles.refresh}>
              {refreshedAt && (
                <Typography.Text className={styles.updated} type='secondary'>
                  {l('devops.historyLogs.updated')} {new Date(refreshedAt).toLocaleTimeString()}
                </Typography.Text>
              )}
              <Checkbox
                checked={autoRefresh}
                onChange={(event) => setAutoRefresh(event.target.checked)}
              >
                {l('devops.historyLogs.auto')}
              </Checkbox>
              <Button icon={<ReloadOutlined />} onClick={() => void load()} loading={loading}>
                {l('devops.historyLogs.refresh')}
              </Button>
            </Space>
          )}
          <Button
            type='text'
            title={fullLabel}
            aria-label={fullLabel}
            icon={wide ? <FullscreenExitOutlined /> : <FullscreenOutlined />}
            onClick={() => setWide(!wide)}
          />
          <Button
            type='text'
            title={l('devops.historyLogs.close')}
            aria-label={l('devops.historyLogs.close')}
            icon={<CloseOutlined />}
            onClick={() => setVisible(false)}
          />
        </Space>
      }
    >
      <section ref={list} className={styles.list} aria-hidden={inspecting} hidden={inspecting}>
        {failed && <Alert type='error' showIcon message={l('devops.historyLogs.failed')} />}
        <div className={styles.toolbar}>
          <Space wrap size='middle'>
            <Segmented
              options={['all', 'readable', 'unreachable', 'abnormal'].map((value) => ({
                value,
                label: l(`sys.logs.${value}`)
              }))}
              value={filter}
              onChange={(v) => {
                setFilter(String(v));
                setPage(1);
              }}
            />
            <Input
              allowClear
              prefix={<SearchOutlined style={{ color: token.colorTextTertiary }} />}
              placeholder={l('devops.historyLogs.find')}
              aria-label={l('devops.historyLogs.find')}
              style={{ width: 246, maxWidth: '100%' }}
              value={search}
              onChange={(e) => {
                setSearch(e.target.value);
                setPage(1);
              }}
            />
          </Space>
          <Space wrap>
            {selectedKeys.length > 0 && (
              <Button type='link' onClick={() => setSelectedKeys([])}>
                {l('devops.historyLogs.clear')}
              </Button>
            )}
            <Typography.Text type={overLimit ? 'danger' : 'secondary'}>
              {selected.length ? byteText(bytes) + ' · ' : ''}
              {l('devops.historyLogs.batchLimit')}
            </Typography.Text>
            <Button
              type='primary'
              icon={<DownloadOutlined />}
              loading={saving}
              disabled={!selected.length || overLimit}
              onClick={saveSelection}
            >
              {l('devops.historyLogs.batch')} {selected.length ? `(${selected.length})` : ''}
            </Button>
          </Space>
        </div>
        <Space wrap size='middle'>
          <Typography.Text type='secondary'>{pods.length} Pod</Typography.Text>
          <Typography.Text type='secondary'>
            {l('sys.logs.availableBytes', '', {
              count: available.length,
              size: byteText(sum(available))
            })}
          </Typography.Text>
          {offline > 0 && <Tag color='orange'>{l('sys.logs.offline', '', { count: offline })}</Tag>}
          {filtered.length !== rows.length && (
            <Typography.Text>
              {l('devops.historyLogs.results', '', { count: filtered.length })}
            </Typography.Text>
          )}
        </Space>
        <Table<LogRow>
          loading={loading}
          dataSource={filtered}
          rowKey={rowId}
          rowSelection={{
            selectedRowKeys: selected.map(rowId),
            preserveSelectedRowKeys: true,
            onChange: (keys) => setSelectedKeys(keys),
            getCheckboxProps: (row) => ({ disabled: !readable(row) })
          }}
          pagination={{
            current: page,
            pageSize: 10,
            showSizeChanger: false,
            hideOnSinglePage: true
          }}
          onChange={(pagination, values, sort, extra) => {
            if (list.current) list.current.scrollTop = 0;
            setPage(extra.action === 'paginate' ? (pagination.current ?? 1) : 1);
            setFilters(values);
            if (!Array.isArray(sort)) setOrder(sort.order ?? null);
          }}
          size='small'
          scroll={{ x: 1300, scrollToFirstRowOnChange: false }}
          locale={{ emptyText: rows.length ? '没有符合条件的日志' : l('devops.historyLogs.empty') }}
          columns={[
            {
              title: '角色',
              width: 78,
              filters: ['JM', 'TM'].map((value) => ({ text: value, value })),
              key: 'role',
              filteredValue: filters.role ?? null,
              render: (_, { pod }) => (
                <Tag color={pod.role === 'JM' ? 'blue' : 'cyan'}>{pod.role}</Tag>
              )
            },
            {
              title: l('sys.logs.storage'),
              width: 102,
              filters: ['Agent', 'NFS'].map((value) => ({ text: value, value })),
              key: 'storage',
              filteredValue: filters.storage ?? null,
              render: (_, row) => <Tag>{storage(row.pod)}</Tag>
            },
            {
              title: '文件 / Pod',
              render: (_, row) => (
                <div style={{ minWidth: 175 }}>
                  {readable(row) ? (
                    <button
                      type='button'
                      className={styles.file}
                      title={row.file.name}
                      aria-label={row.file.name}
                      style={{ color: token.colorLink }}
                      onClick={(event) => inspect(row, 'preview', event.currentTarget)}
                    >
                      <span>{row.file.name.slice(0, -14)}</span>
                      <span>{row.file.name.slice(-14)}</span>
                    </button>
                  ) : (
                    row.file?.name || '无可用文件'
                  )}
                  <span
                    title={row.pod.podName}
                    className={styles.pod}
                    style={{ color: token.colorTextSecondary }}
                  >
                    {row.pod.podName}
                  </span>
                </div>
              )
            },
            {
              title: '运行批次',
              width: 156,
              key: 'start',
              sorter: true,
              sortOrder: order,
              render: (_, { pod, file }) =>
                file?.runId && file.runStarted ? (
                  <Space direction='vertical'>
                    <Typography.Text>
                      第 {runNumber(pod, file)} 次启动 ·{' '}
                      {new Date(file.runStarted).toLocaleString()}
                    </Typography.Text>
                  </Space>
                ) : (
                  '旧日志，批次未知'
                )
            },
            {
              title: '批次状态',
              width: 138,
              filters: ['本次运行', '异常退出', '正常退出', '历史运行', '批次未知'].map((text) => ({
                text,
                value: text
              })),
              key: 'state',
              filteredValue: filters.state ?? null,
              render: (_, { pod, file }) => (
                <Tag
                  color={runState(pod, file).includes('异常退出') ? 'error' : undefined}
                  style={{ whiteSpace: 'normal', overflowWrap: 'anywhere' }}
                >
                  {runState(pod, file)}
                </Tag>
              )
            },
            {
              title: '日志类型',
              width: 110,
              filters: ['主日志', '批次内轮转文件', '标准输出'].map((text) => ({
                text,
                value: text
              })),
              key: 'kind',
              filteredValue: filters.kind ?? null,
              render: (_, { pod, file }) => <Tag>{fileState(pod, file)}</Tag>
            },
            {
              title: '文件更新时间',
              width: 138,
              render: (_, { file }) => (file ? new Date(file.modified).toLocaleString() : '-')
            },

            {
              title: l('devops.historyLogs.size'),
              width: 90,
              render: (_, { file }) => (file ? byteText(file.size) : '-')
            },
            {
              title: l('devops.historyLogs.status'),
              width: 96,
              render: (_, row) => (
                <Tag
                  color={readable(row) ? 'green' : unreachable(row.pod) ? 'orange' : 'default'}
                  style={{ whiteSpace: 'normal' }}
                >
                  {readMode(row)}
                </Tag>
              )
            },
            {
              title: l('global.table.operate'),
              width: 144,
              fixed: 'right',
              render: (_, row) => (
                <Space>
                  {readable(row) && (
                    <>
                      <Button
                        type='link'
                        style={{ padding: 0 }}
                        onClick={(event) => inspect(row, 'preview', event.currentTarget)}
                      >
                        {l('devops.historyLogs.preview')}
                      </Button>
                      <Button type='link' style={{ padding: 0 }} onClick={() => downloadFile(row)}>
                        {l('devops.historyLogs.download')}
                      </Button>
                    </>
                  )}
                  <Button
                    type='link'
                    style={{ padding: 0 }}
                    onClick={(event) => inspect(row, 'details', event.currentTarget)}
                  >
                    {l('devops.historyLogs.details')}
                  </Button>
                </Space>
              )
            }
          ]}
        />
      </section>
      {viewer && <FileInspector viewer={viewer} onChange={setViewer} />}
    </Drawer>
  );
};

function FileInspector({
  viewer,
  onChange
}: {
  viewer: Viewer;
  onChange: (viewer: Viewer) => void;
}) {
  const { rows, index, tab } = viewer;
  const row = rows[index];
  const { pod, file } = row;
  const choose = (position: number) => {
    const target = rows[position];
    if (!target) return;
    onChange({ rows, index: position, tab: readable(target) ? tab : 'details' });
  };
  const choices = useMemo(
    () =>
      rows.map(({ pod, file }, i) => ({
        value: i,
        label: [pod.role, pod.podName, file?.name].filter(Boolean).join(' · ')
      })),
    [rows]
  );

  return (
    <section className={styles.inspector}>
      <div className={styles.navigator}>
        <Space size={4}>
          <Button
            icon={<LeftOutlined />}
            title={l('devops.historyLogs.prev')}
            aria-label={l('devops.historyLogs.prev')}
            disabled={!index}
            onClick={() => choose(index - 1)}
          />
          <span className={styles.position} aria-live='polite'>
            {index + 1} / {rows.length}
          </span>
          <Button
            icon={<RightOutlined />}
            title={l('devops.historyLogs.next')}
            aria-label={l('devops.historyLogs.next')}
            disabled={index >= rows.length - 1}
            onClick={() => choose(index + 1)}
          />
        </Space>
        <Select
          showSearch
          aria-label={l('devops.historyLogs.switch')}
          labelRender={() => (
            <Space size={6}>
              <Tag color={pod.role === 'JM' ? 'blue' : 'cyan'}>{pod.role}</Tag>
              {pod.podName}
              {file && (
                <Typography.Text type='secondary'> · {fileState(pod, file)}</Typography.Text>
              )}
            </Space>
          )}
          optionFilterProp='label'
          className={styles.picker}
          value={index}
          options={choices}
          onChange={choose}
        />
        {readable(row) && (
          <Button type='primary' icon={<DownloadOutlined />} onClick={() => downloadFile(row)}>
            {l('devops.historyLogs.download')}
          </Button>
        )}
      </div>
      <div className={styles.context}>
        <Typography.Text
          copyable={file ? { text: file.name } : false}
          strong
          ellipsis={{ tooltip: file?.name }}
        >
          {file?.name || pod.podName}
        </Typography.Text>
        <Space wrap size={6}>
          <Tag>{storage(pod)}</Tag>
          <Tag color={readable(row) ? 'success' : 'warning'}>{readMode(row)}</Tag>
          {file && (
            <Typography.Text type='secondary'>
              {byteText(file.size)} · {new Date(file.modified).toLocaleString()}
            </Typography.Text>
          )}
        </Space>
      </div>
      <Tabs
        key={rowId(row)}
        className={styles.tabs}
        activeKey={tab}
        onChange={(key) => onChange({ ...viewer, tab: key as Tab })}
        items={[
          {
            key: 'preview',
            label: l('devops.historyLogs.preview'),
            disabled: !readable(row),
            children: readable(row) && <LogReader id={pod.id} {...fileParams(row.file)} />
          },
          {
            key: 'details',
            label: l('devops.historyLogs.details'),
            children: <FileDetails pod={pod} file={file} />
          }
        ]}
      />
    </section>
  );
}

function FileDetails({ pod, file }: LogRow) {
  const evidence = lifecycle(pod);
  const container = evidence.containers?.find((c) => c.name === 'flink-main-container');
  const previous = container?.lastState?.terminated;
  const current = container?.state;
  const text = (value?: string) =>
    value ? (
      <Typography.Text copyable style={{ wordBreak: 'break-all' }}>
        {value}
      </Typography.Text>
    ) : (
      '—'
    );
  const sections = [
    {
      title: l('devops.historyLogs.location'),
      items: [
        { key: 'file', label: '日志文件', children: text(file?.name) },
        {
          key: 'size',
          label: '文件大小',
          children: file ? `${file.size.toLocaleString()} 字节` : '-'
        },
        {
          key: 'modified',
          label: '文件更新时间',
          children: file ? new Date(file.modified).toLocaleString() : '-'
        },
        { key: 'storage', label: l('sys.logs.storage'), children: storage(pod) },
        {
          key: 'directory',
          label: l(pod.storageMode === 'NFS' ? 'sys.logs.nfsDir' : 'devops.historyLogs.directory'),
          children: text(pod.hostLogDir)
        },
        {
          key: 'path',
          label: l(pod.storageMode === 'NFS' ? 'sys.logs.nfsPath' : 'sys.logs.agentPath'),
          children: text(file && pod.hostLogDir ? `${pod.hostLogDir}/${file.name}` : undefined)
        },
        {
          key: 'access',
          label: '访问状态',
          children: readMode({ pod, file })
        }
      ]
    },
    {
      title: l('devops.historyLogs.execution'),
      items: [
        { key: 'role', label: '进程类型', children: pod.role },
        { key: 'pod', label: 'Pod 名称', children: text(pod.podName) },
        { key: 'uid', label: 'Pod UID', children: text(pod.podUid) },
        {
          key: 'node',
          label: '服务器',
          children: (
            <Space direction='vertical'>
              {text(pod.nodeName)}
              {text(pod.hostIp)}
            </Space>
          )
        },
        { key: 'run', label: '运行批次 ID', children: text(file?.runId) },
        {
          key: 'start',
          label: '批次启动时间',
          children: file?.runStarted
            ? new Date(file.runStarted).toLocaleString()
            : '旧日志，批次未知'
        },
        { key: 'state', label: '批次状态', children: runState(pod, file) }
      ]
    },
    {
      title: l('devops.historyLogs.lifecycle'),
      items: [
        { key: 'podState', label: 'Pod 当前状态', children: podState(pod) },
        { key: 'podReason', label: 'Pod 状态原因', children: evidence.reason ?? '—' },
        {
          key: 'restarts',
          label: '容器重启次数',
          children: container?.restartCount ?? '未知'
        },
        {
          key: 'initialization',
          label: '初始化状态',
          children:
            evidence.initContainers
              ?.map((init) => {
                const state = init.state?.waiting ?? init.state?.terminated;
                return `${init.name}: ${state?.reason ?? '无失败证据'} ${state?.message ?? ''}`;
              })
              .join('；') || '无已采集证据'
        },
        {
          key: 'waiting',
          label: '容器等待原因',
          children:
            [current?.waiting?.reason, current?.waiting?.message].filter(Boolean).join(' · ') || '—'
        },
        { key: 'exit', label: '当前容器退出', children: exitDetails(current?.terminated) },
        {
          key: 'previous',
          label: '上次容器退出',
          children: exitDetails(previous)
        },
        { key: 'seen', label: '最近采集时间', children: pod.lastSeen ?? '-' }
      ]
    }
  ];
  return (
    <div className={styles.details}>
      {sections.map(({ title, items }) => (
        <Descriptions
          key={title}
          title={title}
          bordered
          labelStyle={{ width: 146 }}
          contentStyle={{ overflowWrap: 'anywhere' }}
          column={1}
          size='small'
          items={items}
        />
      ))}
    </div>
  );
}

export default HistoryLogs;
