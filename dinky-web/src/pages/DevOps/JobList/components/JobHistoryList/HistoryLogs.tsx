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
import { Alert, Button, Checkbox, Descriptions, Drawer, Input, Segmented, Space, Table, Tag, Typography, message } from 'antd';
import { useCallback, useEffect, useRef, useState } from 'react';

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
type Exit = { exitCode?: number; reason?: string; signal?: number; message?: string; startedAt?: string; finishedAt?: string };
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
    ...new Set(pod.files.map((f) => f.runStarted).filter((time): time is number => !!time))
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
const unreachable = (pod: LogPod) =>
  ['UNAVAILABLE', 'ADDRESS_MISSING'].includes(pod.accessStatus);
const storage = (pod: LogPod) => pod.storageMode === 'NFS' ? 'NFS' : 'Agent';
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
  Object.entries(fileParams(file)).forEach(([k, v]) => { if (v) params.set(k, v); });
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
      {exit.message && <Typography.Paragraph style={{ margin: 0, whiteSpace: 'pre-wrap' }}
        ellipsis={{ rows: 3, expandable: true }}>{exit.message}</Typography.Paragraph>}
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
    body: JSON.stringify(files.map(({ pod, file }) => ({
      id: pod.id, ...fileParams(file)
    })))
  });
  if (response.status === 401 || response.status === 403 || response.redirected) throw new Error('AUTH');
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

const HistoryLogs = ({ instanceId, onClose }: { instanceId: number; onClose: () => void }) => {
  const [opened, setOpened] = useState<FileRow>();
  const [detail, setDetail] = useState<{ pod: LogPod; file?: LogFile }>();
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
        setPods(response.data ?? []);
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
    if (!autoRefresh || opened || detail) return;
    const timer = window.setInterval(() => {
      if (!document.hidden) void load(true);
    }, 5000);
    return () => window.clearInterval(timer);
  }, [autoRefresh, load, opened, detail]);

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
  const filtered = rows.filter(({ pod, file }) => {
    if (filter === 'readable' && !readable({ pod, file })) return false;
    if (filter === 'unreachable' && !unreachable(pod)) return false;
    if (filter === 'abnormal' && !runState(pod, file).includes('异常退出') && !podState(pod).includes('异常退出')) return false;
    return !query || [pod.podName, pod.hostIp, pod.nodeName, pod.podUid, file?.name, file?.runId]
      .some((v) => v?.toLowerCase().includes(query));
  });

  const saveSelection = async () => {
    if (saving || !selected.length || overLimit) return;
    setSaving(true);
    try {
      await downloadBatch(selected, instanceId);
    } catch (e) {
      const code = e instanceof Error ? e.message : '';
      message.error(code === 'AUTH' ? '请检查登录状态与当前租户的访问权限。' :
        code === 'TOO_LARGE' ? '文件总量超过 500 MiB，请分批下载。' :
          '打包下载失败，请刷新列表确认文件仍然可读，并检查打包大小。');
    } finally {
      setSaving(false);
    }
  };

  return (
    <Drawer
      open
      width='min(1560px, 100vw)'
      title={`${l('devops.historyLogs.title')} #${instanceId}`}
      onClose={onClose}
      extra={
        <Space wrap>
          {refreshedAt && (
            <Typography.Text type='secondary'>
              更新于 {new Date(refreshedAt).toLocaleTimeString()}
            </Typography.Text>
          )}
          <Checkbox
            checked={autoRefresh}
            onChange={(event) => setAutoRefresh(event.target.checked)}
          >
            每 5 秒刷新列表
          </Checkbox>
          <Button onClick={() => void load()} loading={loading}>
            {l('devops.historyLogs.refresh')}
          </Button>
        </Space>
      }
    >
      <Space direction='vertical' size='middle' style={{ width: '100%' }}>
        {failed && <Alert type='error' showIcon message={l('devops.historyLogs.failed')} />}

        <Space wrap size='middle'>
          <Typography.Text strong>本执行实例</Typography.Text>
          <span>{pods.length} 个 Pod</span>
          <span>{l('sys.logs.availableBytes', '', { count: available.length, size: byteText(sum(available)) })}</span>
          {offline > 0 && (
            <Tag color='orange'>
              {l('sys.logs.offline', '', { count: offline })}
            </Tag>
          )}
        </Space>
        <Space wrap>
          <Segmented options={['all', 'readable', 'unreachable', 'abnormal'].map((value) => ({
              value, label: l(`sys.logs.${value}`)
            }))} value={filter}
            onChange={(v) => setFilter(String(v))} />
          <Input allowClear placeholder='查找文件、Pod、批次或节点' style={{width: 235}}
            value={search} onChange={(e) => setSearch(e.target.value)} />
          <Button type='primary' loading={saving} disabled={!selected.length || overLimit}
            onClick={saveSelection}>打包下载 {selected.length ? `(${selected.length})` : ''}</Button>
          {selectedKeys.length > 0 && <Button type='link' onClick={() => setSelectedKeys([])}>清空选择</Button>}
          <Typography.Text type={overLimit ? 'danger' : 'secondary'}>
            {selected.length ? `已选 ${byteText(bytes)} · ` : ''}每次最多 20 份 / 500 MiB
          </Typography.Text>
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
          pagination={{ pageSize: 10, showSizeChanger: false }}
          size='small'
          scroll={{ x: 1460, scrollToFirstRowOnChange: false }}
          locale={{ emptyText: rows.length ? '没有符合条件的日志' : l('devops.historyLogs.empty') }}
          columns={[
            {
              title: '角色',
              width: 78,
              filters: ['JM', 'TM'].map((value) => ({ text: value, value })),
              onFilter: (value, row) => row.pod.role === value,
              render: (_, { pod }) => <Tag color={pod.role === 'JM' ? 'blue' : 'cyan'}>{pod.role}</Tag>
            },
            {
              title: l('sys.logs.storage'),
              width: 105,
              filters: ['Agent', 'NFS'].map((value) => ({ text: value, value })),
              onFilter: (value, row) => storage(row.pod) === value,
              render: (_, row) => <Tag>{storage(row.pod)}</Tag>
            },
            {
              title: '文件 / Pod',
              width: 300,
              render: (_, row) => (
                <div style={{ maxWidth: 282 }}>
                  <Typography.Paragraph style={{margin: 0}} ellipsis={{tooltip: row.file?.name}}>
                    {readable(row) ? <Typography.Link onClick={() => setOpened(row)}>{row.file.name}</Typography.Link> : row.file?.name || '无可用文件'}
                  </Typography.Paragraph>
                  <Typography.Paragraph style={{margin: 0}} ellipsis={{tooltip: row.pod.podName}} type='secondary'>
                    {row.pod.podName}
                  </Typography.Paragraph>
                </div>
              )
            },
            {
              title: '运行批次（Pod 内）',
              width: 175,
              sorter: (a, b) => (a.file?.runStarted ?? 0) - (b.file?.runStarted ?? 0),
              defaultSortOrder: 'descend',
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
              width: 170,
              filters: ['本次运行', '异常退出', '正常退出', '历史运行', '批次未知'].map((text) => ({
                text,
                value: text
              })),
              onFilter: (value, row) => runState(row.pod, row.file).includes(String(value)),
              render: (_, { pod, file }) => <Tag style={{ whiteSpace: 'normal', overflowWrap: 'anywhere' }}>{runState(pod, file)}</Tag>
            },
            {
              title: '日志类型',
              width: 120,
              filters: ['主日志', '批次内轮转文件', '标准输出'].map((text) => ({
                text,
                value: text
              })),
              onFilter: (value, row) => fileState(row.pod, row.file) === value,
              render: (_, { pod, file }) => <Tag>{fileState(pod, file)}</Tag>
            },
            {
              title: '文件更新时间',
              width: 170,
              render: (_, { file }) => (file ? new Date(file.modified).toLocaleString() : '-')
            },

            {
              title: l('devops.historyLogs.size'),
              width: 90,
              render: (_, { file }) => (file ? byteText(file.size) : '-')
            },
            {
              title: l('devops.historyLogs.status'),
              width: 135,
              render: (_, row) => (
                <Tag color={readable(row) ? 'green' : unreachable(row.pod) ? 'orange' : 'default'}
                    style={{ whiteSpace: 'normal' }}>{readMode(row)}</Tag>
              )
            },
            {
              title: l('global.table.operate'),
              width: 148,
              fixed: 'right',
              render: (_, row) => (
                <Space>
                  {readable(row) && <>
                    <Typography.Link onClick={() => setOpened(row)}>预览</Typography.Link>
                    <Typography.Link onClick={() => downloadFile(row)}>{l('devops.historyLogs.download')}</Typography.Link>
                  </>}
                  <Button
                    type='link'
                    style={{ padding: 0 }}
                    onClick={() => setDetail(row)}
                  >
                    详情
                  </Button>
                </Space>
              )
            }
          ]}
        />
      </Space>

      {opened && (
        <Drawer open width='min(1140px, 100vw)' title='日志查看' onClose={() => setOpened(undefined)}
          extra={<Button onClick={() => downloadFile(opened)}>下载文件</Button>}>
          <Space direction='vertical' size={4} style={{width: '100%'}}>
            <Typography.Text strong copyable style={{overflowWrap: 'anywhere'}}>{opened.file.name}</Typography.Text>
            <Space wrap>
              <Tag>{opened.pod.role}</Tag>
              <Tag>{storage(opened.pod)}</Tag>
              <Typography.Text type='secondary'>{readMode(opened)}</Typography.Text>
              <Typography.Text type='secondary'>{opened.pod.podName}</Typography.Text>
            </Space>
          </Space>
          <div style={{ marginTop: 16 }}>
            <LogReader id={opened.pod.id} {...fileParams(opened.file)} />
          </div>
        </Drawer>
      )}
      <Drawer
        open={!!detail}
        title='日志详情'
        width='min(640px, 100vw)'
        onClose={() => setDetail(undefined)}
      >
        {detail &&
          (() => {
            const pod = pods.find((item) => item.id === detail.pod.id) ?? detail.pod;
            const file = pod.files?.find((item) => rowId({pod, file: item}) === rowId(detail)) ?? detail.file;
            const container = lifecycle(pod).containers?.find(
              (c) => c.name === 'flink-main-container'
            );
            const previous = container?.lastState?.terminated;
            const current = container?.state;
            const evidence = lifecycle(pod);
            const text = (value?: string) =>
              value ? (
                <Typography.Text copyable style={{ wordBreak: 'break-all' }}>
                  {value}
                </Typography.Text>
              ) : (
                '-'
              );
            return (
              <Descriptions
                bordered
                labelStyle={{ width: 128, minWidth: 128, whiteSpace: 'nowrap' }}
                contentStyle={{ wordBreak: 'break-all' }}
                column={1}
                size='small'
                items={[
                  { key: 'role', label: '进程类型', children: pod.role },
                  { key: 'podReason', label: 'Pod 状态原因', children: evidence.reason ?? '—' },
                  { key: 'waiting', label: '容器等待原因', children: [current?.waiting?.reason, current?.waiting?.message].filter(Boolean).join(' · ') || '—' },
                  { key: 'exit', label: '当前容器退出', children: exitDetails(current?.terminated) },
                  { key: 'run', label: '运行批次 ID', children: text(file?.runId) },
                  {
                    key: 'start',
                    label: '批次启动时间',
                    children: file?.runStarted
                      ? new Date(file.runStarted).toLocaleString()
                      : '旧日志，批次未知'
                  },
                  { key: 'state', label: '批次状态', children: runState(pod, file) },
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
                  { key: 'pod', label: 'Pod 名称', children: text(pod.podName) },
                  { key: 'uid', label: 'Pod UID', children: text(pod.podUid) },
                  { key: 'storage', label: l('sys.logs.storage'), children: storage(pod) },
                  { key: 'directory', label: l(pod.storageMode === 'NFS' ? 'sys.logs.nfsDir' : 'devops.historyLogs.directory'), children: text(pod.hostLogDir) },
                  { key: 'file', label: '日志文件', children: text(file?.name) },
                  {
                    key: 'path',
                    label: l(pod.storageMode === 'NFS' ? 'sys.logs.nfsPath' : 'sys.logs.agentPath'),
                    children: text(file && pod.hostLogDir ? `${pod.hostLogDir}/${file.name}` : undefined)
                  },
                  { key: 'podState', label: 'Pod 当前状态', children: podState(pod) },
                  {
                    key: 'initialization',
                    label: '初始化状态',
                    children:
                      lifecycle(pod)
                        .initContainers?.map((init) => {
                          const state = init.state?.waiting ?? init.state?.terminated;
                          return `${init.name}: ${state?.reason ?? '无失败证据'} ${state?.message ?? ''}`;
                        })
                        .join('；') || '无已采集证据'
                  },
                  {
                    key: 'restarts',
                    label: '容器重启次数',
                    children: container?.restartCount ?? '未知'
                  },
                  {
                    key: 'previous',
                    label: '上次容器退出',
                    children: exitDetails(previous)
                  },
                  { key: 'seen', label: '最近采集时间', children: pod.lastSeen ?? '-' },
                  {
                    key: 'modified',
                    label: '文件更新时间',
                    children: file ? new Date(file.modified).toLocaleString() : '-'
                  },
                  {
                    key: 'size',
                    label: '文件大小',
                    children: file ? `${file.size.toLocaleString()} 字节` : '-'
                  },
                  {
                    key: 'access',
                    label: '访问状态',
                    children: readMode({ pod, file })
                  }
                ]}
              />
            );
          })()}
      </Drawer>
    </Drawer>
  );
};

export default HistoryLogs;
