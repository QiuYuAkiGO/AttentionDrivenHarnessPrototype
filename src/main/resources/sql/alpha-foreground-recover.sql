UPDATE foreground SET state='PAUSED' WHERE state='RUNNING';
UPDATE foreground_actions SET delivery='UNCERTAIN' WHERE delivery='ATTEMPTED';
