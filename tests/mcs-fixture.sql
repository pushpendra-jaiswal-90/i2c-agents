-- The part of MCSCA's MySQL schema the connector reads (Mehta Computer Services, Surat): mnpim holds the accounts of a
-- company and year (comcd = accd for the company itself), mntra the vouchers; a bill is outstanding while
-- amnt - (amntrp + amntrpad) is not zero. Dates are text, dd/mm/yyyy. Used by tests/bookkeeping.sh.
CREATE TABLE mnpim (
  uid varchar(10), srno int, comcd varchar(10) NOT NULL, coyr varchar(10) NOT NULL, accd varchar(20) NOT NULL, acname varchar(100),
  toa varchar(10), grpcd varchar(10), xstno varchar(20), clbal decimal(15,2) DEFAULT 0, PRIMARY KEY (comcd, coyr, accd));
CREATE TABLE mntra (
  auto int AUTO_INCREMENT PRIMARY KEY, uid varchar(10), srno int, cocd varchar(10) NOT NULL, coyr varchar(10) NOT NULL, bkcd varchar(10) NOT NULL,
  trdt varchar(10), vono varchar(20), voex varchar(5), duedt varchar(10), crdr char(1), accd varchar(20), trncd varchar(20),
  amnt decimal(15,2), amntrp decimal(15,2) DEFAULT 0, amntrpad decimal(15,2) DEFAULT 0, refr varchar(30));

INSERT INTO mnpim (comcd, coyr, accd, acname, toa, grpcd, xstno, clbal) VALUES
  ('01', '2026', '01', 'Books Test Company', 'COM~', '', '', 0),
  ('01', '2026', 'D001', 'KIRANA KING PVT. LTD.', 'ACC', 'SD', '27AAACK1234A1Z5', 140000.00),
  ('01', '2026', 'D002', 'Raj Stores', 'ACC', 'SD', '', 20000.00),
  ('01', '2026', 'C001', 'Steel Supply Co', 'ACC', 'SC', '', -80000.00),
  ('01', '2026', 'C002', 'OFFICE MART', 'ACC', 'SC', '', 0),
  ('01', '2026', 'B001', 'HDFC Bank', 'ACC', 'BK', '', 500000.00),
  ('02', '2026', 'D001', 'Another company, same code', 'ACC', 'SD', '', 999.00);
INSERT INTO mntra (cocd, coyr, bkcd, trdt, vono, voex, duedt, crdr, accd, amnt, amntrp, amntrpad) VALUES
  ('01', '2026', 'SALE', '01/12/2026', 'INV-101', '', '31/12/2026', 'D', 'D001', 100000.00, 0, 0),
  ('01', '2026', 'SALE', '05/12/2026', 'INV-102', '', '04/01/2027', 'D', 'D001', 50000.00, 10000.00, 0),
  ('01', '2026', 'SALE', '01/11/2026', 'INV-099', '', '01/12/2026', 'D', 'D001', 5000.00, 4000.00, 1000.00),
  ('01', '2026', 'SALE', '02/12/2026', 'INV-103', '', '01/01/2027', 'D', 'D002', 20000.00, 0, 0),
  ('01', '2026', 'PURC', '03/12/2026', 'SS/77', '', '02/01/2027', 'C', 'C001', 80000.00, 0, 0),
  ('01', '2026', 'BANK', '10/12/2026', 'R-1', '', '', 'C', 'D001', 10000.00, 0, 0),
  ('02', '2026', 'SALE', '01/12/2026', 'X-1', '', '', 'D', 'D001', 999.00, 0, 0);
