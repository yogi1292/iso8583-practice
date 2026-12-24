-- Contactless chip cards count their transactions. The issuer remembers the last count it saw for each card.

CREATE TABLE card_chip (
  card_id    NUMBER(12)  PRIMARY KEY,
  last_atc   NUMBER(5)   NOT NULL,
  seen_at    TIMESTAMP   NOT NULL,
  CONSTRAINT fk_card_chip_card FOREIGN KEY (card_id) REFERENCES card (card_id)
);
