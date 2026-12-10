/**
 * Copyright (c) 2016, Search Solution Corporation. All rights reserved.
 * 
 * Redistribution and use in source and binary forms, with or without 
 * modification, are permitted provided that the following conditions are met:
 * 
 *   * Redistributions of source code must retain the above copyright notice, 
 *     this list of conditions and the following disclaimer.
 * 
 *   * Redistributions in binary form must reproduce the above copyright 
 *     notice, this list of conditions and the following disclaimer in 
 *     the documentation and/or other materials provided with the distribution.
 * 
 *   * Neither the name of the copyright holder nor the names of its contributors may be used to endorse or promote products 
 *     derived from this software without specific prior written permission.
 * 
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND ANY EXPRESS OR IMPLIED WARRANTIES, 
 * INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE 
 * DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, 
 * SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR 
 * SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY,
 * WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE 
 * USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE. 
 */
package com.navercorp.cubridqa.ha_repl.migrate;

import java.io.File;

import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.LineNumberReader;
import java.io.OutputStreamWriter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.navercorp.cubridqa.common.CommonUtils;
import com.navercorp.cubridqa.ha_repl.HoldCasCheck;
import com.navercorp.cubridqa.ha_repl.common.Constants;

public class SQLFileReader {

	private FileInputStream fis = null;
	private InputStreamReader reader = null;
	private LineNumberReader lineReader = null;

	OutputStreamWriter out = null;
	boolean isDML = false;
	boolean hiddenReplicationKey = false;
	// tables of this file given the hidden replication key, directly or from a superclass, by lower-case name
	private final Set<String> tablesWithHiddenKey = new HashSet<String>();

	// the state of the line by line edit of convert ()
	private LineScanner lineScanner;
	private boolean isMultipleLine;
	private boolean shouldBeDeleted;
	private boolean isCreateTableOrClass;
	private boolean isEnumType;

	private static final Pattern CREATE_TABLE_START = Pattern.compile("^CREATE\\s+(TABLE|CLASS)\\b", Pattern.CASE_INSENSITIVE);
	// CREATE TABLE [IF NOT EXISTS] <name>, the name quoted or not and with an owner or not
	private static final Pattern CREATE_TABLE_NAME = Pattern.compile(
			"^\\s*CREATE\\s+(?:TABLE|CLASS)\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?(?:(?:\\[[^\\]]*\\]|\"[^\"]*\"|`[^`]*`|[\\w#$]+)\\s*\\.\\s*)?(?:\\[[^\\]]*\\]|\"[^\"]*\"|`[^`]*`|[\\w#$]+)",
			Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CHARACTER_CLASS);
	// the query of CREATE TABLE ... AS SELECT, matched in the upper-cased statement with its white space collapsed
	private static final Pattern CTAS_QUERY = Pattern.compile("\\bAS \\(? ?(SELECT|WITH)\\b");
	// the superclass list of CREATE TABLE ... UNDER / AS SUBCLASS OF, up to the column list or the next clause
	private static final Pattern SUPERCLASSES = Pattern.compile(
			"\\b(?:UNDER|SUBCLASS\\s+OF)\\s+(.+?)(?=\\s*\\(|\\s+(?:CLASS\\s+ATTRIBUTE|METHOD|FILE|INHERIT|COLLATE|CHARSET|CHARACTER|REUSE_OID|DONT_REUSE_OID|COMMENT|AUTO_INCREMENT)\\b|\\s*;|\\s*$)",
			Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
	private static final Pattern INHERIT = Pattern.compile("\\bINHERIT\\s+", Pattern.CASE_INSENSITIVE);
	// the source of CREATE TABLE <name> LIKE <source> or CREATE TABLE <name> (LIKE <source>), after the name
	private static final Pattern LIKE_SOURCE = Pattern.compile(
			"^\\s*\\(?\\s*LIKE\\s+((?:(?:\\[[^\\]]*\\]|\"[^\"]*\"|`[^`]*`|[\\w#$]+)\\s*\\.\\s*)?(?:\\[[^\\]]*\\]|\"[^\"]*\"|`[^`]*`|[\\w#$]+))",
			Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CHARACTER_CLASS);

	public SQLFileReader(File file) throws Exception {
		this(file, false);
	}

	public SQLFileReader(File file, boolean hiddenReplicationKey) throws Exception {
		this.hiddenReplicationKey = hiddenReplicationKey;
		this.fis = new FileInputStream(file);
		this.reader = new InputStreamReader(fis, "UTF-8");
		this.lineReader = new LineNumberReader(reader);

		String outFilename = file.getAbsolutePath();
		outFilename = outFilename.substring(0, outFilename.lastIndexOf(".")) + ".test";
		File outFile = new File(outFilename);
		if (!outFile.exists()) {
			try {
				outFile.createNewFile();
			} catch (IOException e) {
				throw new RuntimeException(e);
			}
		}

		try {
			out = new OutputStreamWriter(new FileOutputStream(outFile), "UTF-8");
		} catch (IOException e) {
			throw new RuntimeException(e);
		}
	}

	private int CountString(String sourcestr, String countstr) {
		if (!sourcestr.contains(countstr)) {
			return 0;
		}
		int count = 0;
		String startSubString = sourcestr;
		while (startSubString.length() > 0) {
			startSubString = startSubString.substring(startSubString.indexOf(countstr) + 1);
			count++;
			if (!startSubString.contains(countstr)) {
				break;
			}
		}
		return count;
	}

	private EditLine checkEnum(String line, EditLine editLine) {
		if (line == null || editLine == null) {
			return null;
		}
		String startEnumSubString = line.substring(line.toUpperCase().indexOf("ENUM"));
		int countLeftBracket = CountString(startEnumSubString, "(");
		int countRightBracket = CountString(startEnumSubString, ")");
		if (countLeftBracket <= countRightBracket && countRightBracket > 0) {
			String startSubString = line.substring(0, line.toUpperCase().lastIndexOf("'"));
			String endSubString = line.toUpperCase().substring(line.toUpperCase().lastIndexOf("'")).replaceFirst("\\)", ")  PRIMARY KEY");
			line = startSubString + endSubString;
			editLine.setLine(line);
			editLine.setEnumType(false);
			editLine.setCreateTableOrClass(false);
			return editLine;
		} else {
			editLine.setLine(line);
			editLine.setEnumType(true);
			editLine.setCreateTableOrClass(true);
			return editLine;
		}

	}

	// Edited by cn15209 20120627
	// add primary key
	private EditLine editLineForCreateTableOrClass(String line, boolean isCreateTableOrClass, boolean isEnumType) {
		EditLine editLine = new EditLine();
		editLine.setLine(line);
		editLine.setCreateTableOrClass(isCreateTableOrClass);
		editLine.setEnumType(isEnumType);

		if (line.toUpperCase().indexOf("PRIMARY KEY") >= 0) {
			editLine.setCreateTableOrClass(false);
			return editLine;
		}
		if (line.toUpperCase().indexOf("CREATE TABLE") >= 0 || line.toUpperCase().indexOf("CREATE CLASS") >= 0) {
			if (line.toUpperCase().indexOf("ENUM") >= 0 && line.toUpperCase().indexOf("'") >= 0) {
				return checkEnum(line, editLine);
			} else if (line.toUpperCase().indexOf(",") >= 0) {
				if (line.toUpperCase().indexOf("(") != line.toUpperCase().lastIndexOf("(")) {
					if ((line.toUpperCase().substring(line.toUpperCase().indexOf("(") + 1)).indexOf("(") > (line.toUpperCase().substring(line.toUpperCase().indexOf("(") + 1)).indexOf(",")) {
						editLine.setLine(line.replaceFirst(",", " PRIMARY KEY,"));
						editLine.setCreateTableOrClass(false);
						return editLine;
					} else if (line.toUpperCase().indexOf(")") < line.toUpperCase().indexOf(",")) {
						if (line.toUpperCase().indexOf(")") == -1) {
							editLine.setCreateTableOrClass(true);
							return editLine;
						} else {
							if (line.indexOf("(", line.indexOf("(") + 1) > line.indexOf(")")) {
								editLine.setLine(line.replaceFirst("\\)", " PRIMARY KEY ) "));
								editLine.setCreateTableOrClass(false);
								return editLine;

							} else {
								editLine.setLine(line.replaceFirst("\\)", " ) PRIMARY KEY"));
								editLine.setCreateTableOrClass(false);
								return editLine;
							}
						}
					} else {
						editLine.setLine(line.replaceFirst("\\)", ") PRIMARY KEY"));
						editLine.setCreateTableOrClass(false);
						return editLine;
					}
				} else {
					editLine.setLine(line.replaceFirst(",", " PRIMARY KEY,"));
					editLine.setCreateTableOrClass(false);
					return editLine;
				}
			}
			if (line.toUpperCase().indexOf(");") > 0) {
				editLine.setLine(line.replaceFirst("\\);", " PRIMARY KEY);"));
				editLine.setCreateTableOrClass(false);
				return editLine;
			} else if (line.toUpperCase().indexOf(";") > 0 && line.toUpperCase().indexOf("(") == -1) {
				editLine.setCreateTableOrClass(false);
				return editLine;
			} else if (line.toUpperCase().indexOf(")") > 0) {
				if (line.toUpperCase().indexOf("(") == line.toUpperCase().lastIndexOf("(")) {
					editLine.setLine(line.replaceFirst("\\)", " PRIMARY KEY)"));
					editLine.setCreateTableOrClass(false);
					return editLine;
				} else if (line.toUpperCase().indexOf(")") < line.toUpperCase().lastIndexOf(")")) {
					if (line.toUpperCase().lastIndexOf("(") < line.toUpperCase().indexOf(")")) {
						editLine.setLine(line.replaceFirst("\\)", ") PRIMARY KEY"));
						editLine.setCreateTableOrClass(false);
						return editLine;
					} else {
						editLine.setLine(line.replaceFirst("\\)", " PRIMARY KEY)"));
						editLine.setCreateTableOrClass(false);
						return editLine;
					}
				} else {
					editLine.setLine(line.replaceFirst("\\)", ") PRIMARY KEY"));
					editLine.setCreateTableOrClass(false);
					return editLine;
				}
			} else {
				editLine.setCreateTableOrClass(true);
				return editLine;
			}
		}
		if (true == isCreateTableOrClass) {
			if (line.toUpperCase().indexOf("ENUM") >= 0 && line.toUpperCase().indexOf("'") >= 0) {
				return checkEnum(line, editLine);
			} else if (true == isEnumType && line.contains(")")) {
				String startSubString = line.substring(0, line.toUpperCase().lastIndexOf("'"));
				String endSubString = line.toUpperCase().substring(line.toUpperCase().lastIndexOf("'")).replaceFirst("\\)", ")  PRIMARY KEY");
				line = startSubString + endSubString;
				editLine.setLine(line);
				editLine.setEnumType(false);
				editLine.setCreateTableOrClass(false);
				return editLine;
			} else if (line.toUpperCase().indexOf(",") >= 0) {
				if (line.toUpperCase().indexOf("(") >= 0) {
					if (line.toUpperCase().indexOf("(") > line.toUpperCase().indexOf(",")) {
						editLine.setLine(line.replaceFirst(",", " PRIMARY KEY,"));
						editLine.setCreateTableOrClass(false);
						return editLine;
					} else if (line.toUpperCase().indexOf(")") < line.toUpperCase().indexOf(",")) {
						if (line.indexOf("(", line.indexOf("(") + 1) > line.indexOf(")")) {
							if (line.indexOf(",") > line.indexOf(")") && line.indexOf("(") < line.indexOf(")")) {
								String temp = line.substring(line.indexOf("(") + 1, line.indexOf(")"));
								String str[] = temp.split(" ");
								if (str.length > 1) {
									editLine.setLine(line.replaceFirst("\\)", " PRIMARY KEY ) "));
									editLine.setCreateTableOrClass(false);
									return editLine;

								} else {
									editLine.setLine(line.replaceFirst("\\)", " ) PRIMARY KEY  "));
									editLine.setCreateTableOrClass(false);
									return editLine;
								}
							} else {
								editLine.setLine(line.replaceFirst("\\)", " PRIMARY KEY ) "));
								editLine.setCreateTableOrClass(false);
								return editLine;
							}
						} else {
							editLine.setLine(line.replaceFirst("\\)", " ) PRIMARY KEY"));
							editLine.setCreateTableOrClass(false);
							return editLine;
						}
					} else {
						editLine.setLine(line.replaceFirst("\\)", ") PRIMARY KEY"));
						editLine.setCreateTableOrClass(false);
						return editLine;
					}
				} else {
					if (line.toUpperCase().indexOf("'") >= 0) {
						editLine.setLine(line.replaceFirst("\\)", ") PRIMARY KEY"));
						editLine.setCreateTableOrClass(false);
						return editLine;
					} else {
						editLine.setLine(line.replaceFirst(",", " PRIMARY KEY,"));
						editLine.setCreateTableOrClass(false);
						return editLine;
					}
				}
			}
			if (line.toUpperCase().indexOf(");") > 0) {
				editLine.setLine(line.replaceFirst("\\);", " PRIMARY KEY);"));
				editLine.setCreateTableOrClass(false);
				return editLine;
			} else if (line.toUpperCase().trim().length() > 0) {
				if (line.toUpperCase().trim().equals("(")) { // only (
					editLine.setCreateTableOrClass(true);
					return editLine;
				} else if (line.toUpperCase().indexOf(")") < line.toUpperCase().lastIndexOf(")")) {
					if (line.toUpperCase().lastIndexOf("(") < line.toUpperCase().indexOf(")")) {
						editLine.setLine(line.replaceFirst("\\)", ") PRIMARY KEY"));
						editLine.setCreateTableOrClass(false);
						return editLine;
					} else {
						editLine.setLine(line.replaceFirst("\\)", " PRIMARY KEY)"));
						editLine.setCreateTableOrClass(false);
						return editLine;
					}
				} else {
					editLine.setLine(line + " PRIMARY KEY");
					editLine.setCreateTableOrClass(false);
					return editLine;
				}
			} else {
				editLine.setCreateTableOrClass(true);
				return editLine;
			}
		}
		return editLine;
	}

	private class EditLine {
		private String line = "";
		private boolean isCreateTableOrClass = false;
		private boolean isEnumType = false;

		public EditLine() {
			setLine("");
			setCreateTableOrClass(false);
			setEnumType(false);
		}

		public void setLine(String line) {
			this.line = line;
		}

		public String getLine() {
			return line;
		}

		public void setCreateTableOrClass(boolean isCreateTableOrClass) {
			this.isCreateTableOrClass = isCreateTableOrClass;
		}

		public boolean isCreateTableOrClass() {
			return isCreateTableOrClass;
		}

		public void setEnumType(boolean isEnumType) {
			this.isEnumType = isEnumType;
		}

		public boolean isEnumType() {
			return isEnumType;
		}

	}

	public void convert() throws IOException {
		String line = null;
		lineScanner = new LineScanner();
		isMultipleLine = false;
		shouldBeDeleted = false;
		out.write("--test:" + Constants.LINE_SEPARATOR);
		isCreateTableOrClass = false;
		isEnumType = false;
		// the lines of a CREATE TABLE statement, kept until its end to give it a hidden replication key
		List<String> createTable = null;
		while ((line = lineReader.readLine()) != null) {
			line = line.trim();
			if (hiddenReplicationKey) {
				if (createTable == null && !isMultipleLine && !lineScanner.isInPlcsqlText() && CREATE_TABLE_START.matcher(line).find()) {
					createTable = new ArrayList<String>();
				}
				if (createTable != null) {
					if (line.startsWith("--")) {
						// a comment in the statement: convertLine writes only $HOLDCAS_ON/OFF of it
						convertLine(line, false);
						continue;
					}
					createTable.add(line);
					if (line.endsWith(";")) {
						convertCreateTable(createTable);
						createTable = null;
					}
					continue;
				}
			}
			convertLine(line, true);
		}
		if (createTable != null) {
			convertCreateTable(createTable);
		}
		out.flush();
		out.close();
	}

	/**
	 * Gives a CREATE TABLE statement an invisible replication key column and converts its lines. A statement with a
	 * primary key, a subclass, a table with REPLICATION OFF and a copy by LIKE are left as they are. A partitioned
	 * table needs its partition key in a unique key, so it keeps the primary key on its first column.
	 */
	private void convertCreateTable(List<String> lines) throws IOException {
		StringBuilder sb = new StringBuilder();
		for (int i = 0; i < lines.size(); i++) {
			if (i > 0) {
				sb.append('\n');
			}
			sb.append(lines.get(i));
		}
		String stmt = sb.toString();
		// The clauses are looked for without the string literals and comments of the statement, so that a
		// DEFAULT ' under ' is not taken for a superclass list. The masked text keeps every offset of the statement.
		String masked = maskLiteralsAndComments(stmt);
		String upper = masked.toUpperCase().replaceAll("\\s+", " ");
		// In CREATE TABLE ... AS SELECT only the part before the query defines the table: a window function in the
		// query has its own PARTITION BY.
		Matcher q = CTAS_QUERY.matcher(upper);
		boolean ctas = q.find();
		String head = ctas ? upper.substring(0, q.start()) : upper;

		if (head.contains("PARTITION BY")) {
			for (String l : lines) {
				convertLine(l, true);
			}
			return;
		}

		String edited = null;
		boolean hasHiddenKey = false;
		Matcher m = CREATE_TABLE_NAME.matcher(masked);
		boolean named = m.find();
		Matcher like = named ? LIKE_SOURCE.matcher(masked.substring(m.end())) : null;
		boolean subclass = head.contains(" UNDER ") || head.contains("SUBCLASS OF");
		if (named && subclass) {
			// A subclass inherits the hidden key of its superclasses. When two of them have it, the names conflict,
			// so the subclass takes the one of the first.
			List<String> keyed = new ArrayList<String>();
			Matcher s = SUPERCLASSES.matcher(masked);
			if (s.find()) {
				for (String parent : s.group(1).split(",")) {
					String name = tableName(parent);
					if (tablesWithHiddenKey.contains(name)) {
						keyed.add(parent.trim());
					}
				}
			}
			hasHiddenKey = !keyed.isEmpty();
			if (keyed.size() > 1) {
				String resolution = Constants.HIDDEN_REPLICATION_KEY_NAME + " OF " + keyed.get(0);
				Matcher i = INHERIT.matcher(masked);
				if (i.find()) {
					edited = stmt.substring(0, i.end()) + resolution + ", " + stmt.substring(i.end());
				} else {
					int end = masked.lastIndexOf(';');
					if (end < 0) {
						end = stmt.length();
					}
					edited = stmt.substring(0, end) + " INHERIT " + resolution + stmt.substring(end);
				}
			}
		} else if (named && like.find()) {
			// A copy by LIKE takes the columns of its source, with the hidden key when the source has it, and
			// cannot have a column of its own.
			hasHiddenKey = tablesWithHiddenKey.contains(tableName(like.group(1)));
		} else if (named && !head.contains("PRIMARY KEY") && !upper.contains("REPLICATION OFF")) {
			String rest = stmt.substring(m.end());
			String restUpper = rest.trim().toUpperCase();
			String def = ctas ? Constants.HIDDEN_REPLICATION_KEY_DEF_FOR_CTAS : Constants.HIDDEN_REPLICATION_KEY_DEF;
			if (restUpper.startsWith("(")) {
				int p = m.end() + rest.indexOf('(') + 1;
				edited = stmt.substring(0, p) + def + ", " + stmt.substring(p);
			} else if (ctas && (restUpper.startsWith("AS ") || restUpper.startsWith("AS\n") || restUpper.startsWith("REPLACE ") || restUpper.startsWith("IGNORE "))) {
				edited = stmt.substring(0, m.end()) + " (" + def + ")" + rest;
			}
			hasHiddenKey = edited != null;
		}
		if (named) {
			String name = tableName(m.group());
			if (hasHiddenKey) {
				tablesWithHiddenKey.add(name);
			} else {
				tablesWithHiddenKey.remove(name);
			}
		}
		if (edited == null) {
			for (String l : lines) {
				convertLine(l, false);
			}
		} else {
			for (String l : edited.split("\n", -1)) {
				convertLine(l, false);
			}
		}
	}

	/**
	 * The statement with the text of its string literals ('...', with '' inside) and of its comments (-- and // to
	 * the end of the line, and the C style ones) turned into spaces, so that every offset stays the same. A quoted
	 * identifier ("...", `...`, [...]) is kept.
	 */
	static String maskLiteralsAndComments(String stmt) {
		char[] c = stmt.toCharArray();
		int i = 0;
		while (i < c.length) {
			char ch = c[i];
			char next = i + 1 < c.length ? c[i + 1] : 0;
			if (ch == '\'') {
				i++;
				while (i < c.length) {
					if (c[i] == '\'') {
						if (i + 1 < c.length && c[i + 1] == '\'') {
							c[i++] = ' ';
							c[i++] = ' ';
							continue;
						}
						break;
					}
					if (c[i] != '\n') {
						c[i] = ' ';
					}
					i++;
				}
				i++;
			} else if ((ch == '-' && next == '-') || (ch == '/' && next == '/')) {
				while (i < c.length && c[i] != '\n') {
					c[i++] = ' ';
				}
			} else if (ch == '/' && next == '*') {
				while (i < c.length && !(c[i] == '*' && i + 1 < c.length && c[i + 1] == '/')) {
					if (c[i] != '\n') {
						c[i] = ' ';
					}
					i++;
				}
				for (int k = 0; k < 2 && i < c.length; k++) {
					c[i++] = ' ';
				}
			} else if (ch == '"' || ch == '`' || ch == '[') {
				char close = ch == '[' ? ']' : ch;
				i++;
				while (i < c.length && c[i] != close) {
					i++;
				}
				i++;
			} else {
				i++;
			}
		}
		return new String(c);
	}

	/** The table name of "[CREATE TABLE ...] [owner.]name", unquoted and in lower case. */
	private static String tableName(String s) {
		String[] tokens = s.trim().split("\\s+");
		String name = tokens[tokens.length - 1];
		int dot = name.lastIndexOf('.');
		if (dot >= 0) {
			name = name.substring(dot + 1);
		}
		return name.replaceAll("[\\[\\]\"`]", "").toLowerCase();
	}

	private void convertLine(String line, boolean addPrimaryKey) throws IOException {
		EditLine editLine = null;
		HoldCasCheck holdCasCheck;
		{
			if (line.equals("")) {
				if (isMultipleLine) {
					out.write("\\" + Constants.LINE_SEPARATOR);
				} else {
					out.write(Constants.LINE_SEPARATOR);
				}
				return;
			}
			if (line.startsWith("--")) {
				holdCasCheck = HoldCasCheck.checkRaw(line);
				if (holdCasCheck.isHoldCas()) {
					out.write("$HOLDCAS_" + (holdCasCheck.isSwitchOn() ? "ON" : "OFF") + Constants.LINE_SEPARATOR);
				}
				// Exclude everything other than holdCas (server-message, etc.)
				return;
			}

			// edited by cn15209 20120627
			if (addPrimaryKey) {
				editLine = editLineForCreateTableOrClass(line, isCreateTableOrClass, isEnumType);
				line = editLine.getLine();
				isCreateTableOrClass = editLine.isCreateTableOrClass();
				isEnumType = editLine.isEnumType();
			}
			lineScanner.scan(line);
			if (line.endsWith(";")) {
				if (lineScanner.isInPlcsqlText()) {
					out.write(line + " \\" + Constants.LINE_SEPARATOR);
				} else {
					if (isMultipleLine) {
						// last line among multiple lines.
						if (!shouldBeDeleted) {
							out.write(line + Constants.LINE_SEPARATOR);
							addCheckPoint();
						}
					} else {
						// single line statement
						shouldBeDeleted = shouldBeDeleted(line);
						isDML = isDML(line);
						if (!shouldBeDeleted) {
							out.write(line + Constants.LINE_SEPARATOR);
							addCheckPoint();
						}
					}
					isMultipleLine = false;
					shouldBeDeleted = false;
					isDML = false;
				}
			} else {
				if (isMultipleLine) {
					// middle line among multiple lines.
					if (!shouldBeDeleted) {
						out.write(line + " \\" + Constants.LINE_SEPARATOR);
					}
				} else {
					// first line among multipe lines.
					shouldBeDeleted = shouldBeDeleted(line);
					if (!shouldBeDeleted) {
						isDML = isDML(line);
						out.write(line + " \\" + Constants.LINE_SEPARATOR);
					}
					isMultipleLine = true;
				}
			}
			if (lineScanner.isStatementEnd()) {
				lineScanner.clear();
			}
		}
	}

	private void addCheckPoint() throws IOException {
		out.write("--check:" + Constants.LINE_SEPARATOR);

		if (this.isDML) {
			out.write("$HC_CHECK_FOR_DML" + Constants.LINE_SEPARATOR);
		} else {
			// added by cn15209 2012.08.07
			out.write("@HC_CHECK_FOR_EACH_STATEMENT");
		}
		out.write("" + Constants.LINE_SEPARATOR);
		out.write("--test:" + Constants.LINE_SEPARATOR);
	}

	private boolean shouldBeDeleted(String line) {
		String n1 = line.toUpperCase();
		if (n1.startsWith("AUTOCOMMIT"))
			return true;
		if (n1.startsWith("ROLLBACK"))
			return true;
		if (n1.startsWith("COMMIT"))
			return true;
		if (n1.startsWith("$"))
			return true;
		if (n1.startsWith("SHOW"))
			return true;
		if (n1.startsWith("CALL"))
			return true;
		if (n1.startsWith("SELECT")) {
			if (n1.indexOf("INCR") == -1 && n1.indexOf("DECR") == -1) {
				return true;
			}
		}
		// n1 = CommonUtils.replace(n1, " ", "");
		// if (n1.startsWith("SETSYSTEMPARAMETERS"))
		// return true;
		return false;
	}

	private boolean isDML(String firstLine) {
		String n1 = firstLine.toUpperCase();
		if (n1.startsWith("SELECT")) {
			if (n1.indexOf("INCR") != -1 || n1.indexOf("DECR") != -1)
				return true;
		}
		if (n1.startsWith("INSERT "))
			return true;
		if (n1.startsWith("UPDATE "))
			return true;
		if (n1.startsWith("DELETE "))
			return true;
		if (n1.startsWith("TRUNCATE "))
			return true;
		if (n1.startsWith("MERGE "))
			return true;
		if (n1.startsWith("REPLACE "))
			return true;
		if (n1.startsWith("PREPARE "))
			return true;
		if (n1.startsWith("EXECUTE "))
			return true;
		if (n1.startsWith("DO "))
			return true;

		n1 = CommonUtils.replace(n1, " ", "");
		if (n1.startsWith("DEALLOCATEPREPARE"))
			return true;
		if (n1.startsWith("DEALLOCATEPREPARE"))
			return true;
		return false;
	}

	public void close() {
		try {
			if (lineReader != null) {
				lineReader.close();
			}
		} catch (Exception e) {
		}
		try {
			if (reader != null) {
				reader.close();
			}
		} catch (Exception e) {
		}

		try {
			if (fis != null) {
				fis.close();
			}
		} catch (Exception e) {
		}

		try {
			if (out != null) {
				out.close();
			}
		} catch (Exception e) {
		}

	}
}
