-- Character offsets per original speech segment. Legacy rows use deterministic rule splitting.
ALTER TABLE vb_segment ADD COLUMN speech_breaks JSON NULL;
