import { Card, Empty, List, Typography } from 'antd';
import { useState } from 'react';
import { api } from '../../api/client';
import type { ChunkSource, Citation } from '../../api/types';
import { ErrorState, LoadingState } from '../../components/StateViews';

/** Shows the sources of one answer; opening a source re-checks the caller's ACL on the server. */
export default function CitationPanel({ citations }: { citations: Citation[] }) {
  const [open, setOpen] = useState<string | null>(null);
  const [chunk, setChunk] = useState<ChunkSource | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<unknown>(null);

  const key = (c: Citation) => `${c.documentVersionId}:${c.chunkIndex}`;
  const show = async (c: Citation) => {
    setOpen(key(c));
    setChunk(null);
    setError(null);
    setLoading(true);
    try {
      setChunk(
        await api<ChunkSource>(
          `/api/v1/documents/${c.documentId}/versions/${c.documentVersionId}/chunks/${c.chunkIndex}`,
        ),
      );
    } catch (e) {
      setError(e);
    } finally {
      setLoading(false);
    }
  };

  return (
    <Card title="Citations" size="small" data-testid="citation-panel">
      {citations.length === 0 ? (
        <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="No citations for this answer" />
      ) : (
        <List
          size="small"
          dataSource={citations}
          renderItem={(c, i) => (
            <List.Item key={key(c)} style={{ display: 'block' }}>
              <Typography.Link onClick={() => void show(c)}>
                [{c.sourceId ?? `S${i + 1}`}] {c.title}
              </Typography.Link>
              <div>
                <Typography.Text type="secondary">
                  {c.versionNumber ? `v${c.versionNumber} · ` : ''}
                  {c.pageNumber ? `page ${c.pageNumber} · ` : ''}
                  {c.sectionPath ?? `chunk ${c.chunkIndex}`}
                </Typography.Text>
              </div>
              {open === key(c) && (
                <div style={{ marginTop: 8 }}>
                  {loading && <LoadingState />}
                  {error !== null && <ErrorState error={error} />}
                  {chunk && (
                    <Typography.Paragraph style={{ whiteSpace: 'pre-wrap', background: '#fafafa', padding: 8 }}>
                      {chunk.text}
                    </Typography.Paragraph>
                  )}
                </div>
              )}
            </List.Item>
          )}
        />
      )}
    </Card>
  );
}
