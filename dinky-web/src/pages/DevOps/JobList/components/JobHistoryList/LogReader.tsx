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

import styles from './HistoryLogs.less';
import { API_CONSTANTS } from '@/services/endpoints';
import { request } from '@umijs/max';
import { l } from '@/utils/intl';
import {
  Alert,
  Button,
  Checkbox,
  Empty,
  Input,
  Pagination,
  Space,
  Spin,
  Typography,
  message,
  theme
} from 'antd';
import { useEffect, useMemo, useRef, useState } from 'react';

type Chunk = {
  text: string;
  offset: number;
  end: number;
  size: number;
};

const chunkLimit = 65536;
const pageSize = 150;
const isFailure =
  /\b(ERROR|FATAL|SEVERE|OOMKilled|Caused by|Exception|FAILED)\b|\b\w+(Exception|Error)\b|Recovery is suppressed/i;
const isWarning = /\bWARN(ING)?\b/i;

// Highlight literal matches only. Logs and search strings are always rendered as React text.
const highlight = (line: string, keyword: string) => {
  if (!keyword) return line;
  const escaped = keyword.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  const expression = new RegExp(escaped, 'gi');
  const parts: React.ReactNode[] = [];
  let cursor = 0;
  for (let i = 0; i < 100; i++) {
    const hit = expression.exec(line);
    if (!hit) break;
    parts.push(line.slice(cursor, hit.index), <mark key={hit.index}>{hit[0]}</mark>);
    cursor = expression.lastIndex;
  }
  parts.push(line.slice(cursor));
  return parts;
};

export default function LogReader(props: { id: number; fileName: string; fileId?: string }) {
  const { id, fileName, fileId } = props;
  const { token } = theme.useToken();
  const [range, setRange] = useState({ offset: -1, limit: chunkLimit });
  const [chunk, setChunk] = useState<Chunk>();
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState(false);
  const [byteOffset, setByteOffset] = useState('');
  const [keyword, setKeyword] = useState('');
  const [failuresOnly, setFailuresOnly] = useState(false);
  const [wrap, setWrap] = useState(true);
  const [page, setPage] = useState(1);
  const [selected, setSelected] = useState(0);
  const panel = useRef<HTMLDivElement>(null);
  const current = useRef<HTMLDivElement>(null);

  useEffect(() => {
    const controller = new AbortController();
    setLoading(true);
    setError(false);
    request(`${API_CONSTANTS.JOB_LOG_FILES}/${id}/preview`, {
      params: { fileName, fileId, ...range },
      signal: controller.signal,
      skipErrorHandler: true
    })
      .then((result) => {
        if (controller.signal.aborted) return;
        const next = result?.data as Chunk;
        if (
          typeof next?.text !== 'string' ||
          ![next.offset, next.end, next.size].every(Number.isSafeInteger) ||
          next.offset < 0 ||
          next.end < next.offset ||
          next.end > next.size ||
          next.end - next.offset > range.limit ||
          (next.end === next.offset && next.end < next.size)
        )
          throw new Error('invalid log range');
        setChunk(next);
      })
      .catch(() => {
        if (!controller.signal.aborted) {
          setError(true);
          setChunk(undefined);
        }
      })
      .finally(() => {
        if (!controller.signal.aborted) setLoading(false);
      });
    return () => controller.abort();
  }, [id, fileName, fileId, range]);

  const allRows = useMemo(
    () =>
      (chunk?.text || '').split(/\r?\n/).map((text, index) => ({
        text,
        index,
        failure: isFailure.test(text),
        warning: isWarning.test(text)
      })),
    [chunk]
  );
  const rows = useMemo(
    () => (failuresOnly ? allRows.filter((r) => r.failure) : allRows),
    [allRows, failuresOnly]
  );
  const matches = useMemo(() => {
    const search = keyword.toLowerCase();
    return search
      ? rows.flatMap((row, i) => (row.text.toLowerCase().includes(search) ? [i] : []))
      : [];
  }, [keyword, rows]);
  const match = matches[selected];

  useEffect(() => {
    if (matches.length) setPage(Math.floor(matches[0] / pageSize) + 1);
    else if (range.offset === -1) setPage(Math.max(1, Math.ceil(rows.length / pageSize)));
    else setPage(1);
    setSelected(0);
  }, [matches, range.offset, rows.length]);

  useEffect(() => {
    const box = panel.current;
    if (!box || loading) return;
    box.scrollLeft = 0;
    if (current.current)
      box.scrollTop = Math.max(0, current.current.offsetTop - box.clientHeight / 3);
    else
      box.scrollTop =
        !keyword && range.offset === -1 && page * pageSize >= rows.length ? box.scrollHeight : 0;
  }, [page, match, loading, keyword, range, rows]);

  const move = (delta: number) => {
    if (!matches.length) return;
    if (matches.length === 1 && current.current && panel.current) {
      panel.current.scrollTop = Math.max(
        0,
        current.current.offsetTop - panel.current.clientHeight / 3
      );
      return;
    }
    const next = (selected + delta + matches.length) % matches.length;
    setSelected(next);
    setPage(Math.floor(matches[next] / pageSize) + 1);
  };
  const start = (page - 1) * pageSize;
  const jump = (offset: number, limit = chunkLimit) => setRange({ offset, limit });
  const prevOffset = Math.max(0, (chunk?.offset ?? 0) - chunkLimit);
  const jumpToOffset = () => {
    if (!chunk || !chunk.size || loading) return;
    const offset = Number(byteOffset.trim());
    if (!/^\d+$/.test(byteOffset.trim()) || !Number.isSafeInteger(offset) || offset >= chunk.size) {
      message.warning(`请填写 0 至 ${chunk.size - 1} 之间的整数字节偏移。`);
      return;
    }
    jump(offset);
  };

  return (
    <div className={styles.reader}>
      <Space wrap size='small'>
        <Input
          allowClear
          value={keyword}
          style={{ width: 255 }}
          maxLength={128}
          placeholder={l('devops.historyLogs.searchText')}
          aria-label={l('devops.historyLogs.searchText')}
          onChange={(event) => setKeyword(event.target.value)}
          onPressEnter={(event) => move(event.shiftKey ? -1 : 1)}
        />
        <Typography.Text type='secondary'>
          {matches.length ? selected + 1 : 0} / {matches.length} 行
        </Typography.Text>
        <Button disabled={!matches.length} onClick={() => move(-1)}>
          上一处
        </Button>
        <Button disabled={!matches.length} onClick={() => move(1)}>
          下一处
        </Button>
        <Checkbox
          checked={failuresOnly}
          onChange={(event) => setFailuresOnly(event.target.checked)}
        >
          仅异常行
        </Checkbox>
        <Checkbox checked={wrap} onChange={(event) => setWrap(event.target.checked)}>
          自动换行
        </Checkbox>
      </Space>
      {error && (
        <Alert
          type='error'
          showIcon
          message={l('sys.logs.readError')}
          action={
            <Button size='small' onClick={() => setRange({ ...range })}>
              重试
            </Button>
          }
        />
      )}
      <Spin spinning={loading}>
        <div
          ref={panel}
          role='region'
          aria-label='日志预览'
          tabIndex={0}
          style={{
            position: 'relative',
            overflow: 'auto',
            overscrollBehavior: 'contain',
            height: '100%',
            border: `1px solid ${token.colorBorderSecondary}`,
            backgroundColor: token.colorFillQuaternary,
            borderRadius: token.borderRadius,
            padding: 8,
            font: '13px/21px Consolas, monospace'
          }}
        >
          {!loading && !error && (!chunk?.text || !rows.length) && (
            <Empty description={chunk?.text ? '本段没有异常行' : '暂无日志内容'} />
          )}
          {!error &&
            !!chunk?.text &&
            rows.slice(start, start + pageSize).map((row, index) => {
              const focused = start + index === match;
              return (
                <div
                  key={row.index}
                  ref={focused ? current : undefined}
                  style={{
                    display: 'flex',
                    width: wrap ? '100%' : 'max-content',
                    minWidth: '100%',
                    color: row.failure
                      ? token.colorErrorText
                      : row.warning
                        ? token.colorWarningText
                        : token.colorText,
                    background: focused
                      ? token.colorPrimaryBg
                      : row.failure
                        ? token.colorErrorBg
                        : undefined
                  }}
                >
                  <span
                    style={{
                      width: 56,
                      flexShrink: 0,
                      textAlign: 'right',
                      paddingRight: 14,
                      color: token.colorTextTertiary,
                      userSelect: 'none'
                    }}
                  >
                    {row.index + 1}
                  </span>
                  <span
                    style={{
                      whiteSpace: wrap ? 'pre-wrap' : 'pre',
                      overflowWrap: 'anywhere',
                      minWidth: 0
                    }}
                  >
                    {highlight(row.text, keyword)}
                  </span>
                </div>
              );
            })}
        </div>
      </Spin>
      <Space wrap size='small'>
        <Button disabled={loading} onClick={() => jump(0)}>
          开头
        </Button>
        <Button
          disabled={loading || !chunk?.offset}
          onClick={() => chunk && jump(prevOffset, chunk.offset - prevOffset)}
        >
          上一段
        </Button>
        <Button
          disabled={loading || !chunk || chunk.end >= chunk.size}
          onClick={() => chunk && jump(chunk.end)}
        >
          下一段
        </Button>
        <Button disabled={loading} onClick={() => jump(-1)}>
          最新末尾
        </Button>
        <Input.Search
          style={{ width: 236 }}
          placeholder='字节偏移（从 0 开始）'
          inputMode='numeric'
          disabled={loading || !chunk?.size}
          value={byteOffset}
          onSearch={jumpToOffset}
          enterButton='跳转'
          onChange={(event) => setByteOffset(event.target.value)}
        />
        {chunk && (
          <Typography.Text type='secondary'>
            偏移 [{chunk.offset.toLocaleString()}, {chunk.end.toLocaleString()}) · 共{' '}
            {chunk.size.toLocaleString()} 字节
          </Typography.Text>
        )}
      </Space>
      <Space wrap>
        <Typography.Text type='secondary'>
          单段最多 64 KiB，行号按段计算，首尾可能为不完整行。
        </Typography.Text>
        <Pagination
          simple
          hideOnSinglePage
          current={page}
          pageSize={pageSize}
          total={rows.length}
          onChange={setPage}
          showSizeChanger={false}
        />
      </Space>
    </div>
  );
}
