UPDATE events SET retries=0, retry_at=0 WHERE state='PENDING';
