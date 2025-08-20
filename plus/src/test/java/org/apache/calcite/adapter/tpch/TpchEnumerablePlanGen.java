/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to you under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.calcite.adapter.tpch;

import com.google.common.base.Throwables;

import org.apache.calcite.adapter.enumerable.EnumerableConvention;
import org.apache.calcite.adapter.enumerable.EnumerableRules;
import org.apache.calcite.config.CalciteConnectionProperty;
import org.apache.calcite.config.Lex;
import org.apache.calcite.plan.ConventionTraitDef;
import org.apache.calcite.plan.RelOptRule;
import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.plan.RelTraitSet;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelRoot;
import org.apache.calcite.schema.SchemaPlus;
import org.apache.calcite.sql.SqlExplainFormat;
import org.apache.calcite.sql.SqlExplainLevel;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.parser.SqlParser;
import org.apache.calcite.tools.FrameworkConfig;
import org.apache.calcite.tools.Frameworks;
import org.apache.calcite.tools.Planner;
import org.apache.calcite.tools.RuleSets;

import com.google.common.collect.ImmutableList;

import org.junit.jupiter.api.Test;

import java.util.Properties;

import static org.apache.calcite.adapter.tpch.TpchTest.QUERY_ARRAY;
import static org.apache.calcite.plan.RelOptRules.ABSTRACT_RELATIONAL_RULES;
import static org.apache.calcite.plan.RelOptRules.ABSTRACT_RULES;
import static org.apache.calcite.plan.RelOptRules.BASE_RULES;
import static org.apache.calcite.plan.RelOptRules.CONSTANT_REDUCTION_RULES;
import static org.apache.calcite.rel.rules.CoreRules.FILTER_SUB_QUERY_TO_CORRELATE;
import static org.apache.calcite.rel.rules.CoreRules.JOIN_SUB_QUERY_TO_CORRELATE;
import static org.apache.calcite.rel.rules.CoreRules.PROJECT_SUB_QUERY_TO_CORRELATE;

/**
 * Generate physical Enumerable plans for all 22 TPC-H queries.
 * Uses Volcano planner with EnumerableConvention, RelDistribution for joins,
 * and no extra collation beyond what queries demand.
 */
public class TpchEnumerablePlanGen
{

  private static FrameworkConfig frameworkConfig(SchemaPlus rootSchema)
  {
    // Add logical rules for rewrites, plus explicitly required Enumerable physical rules
    final ImmutableList.Builder<RelOptRule> rules = ImmutableList.builder();
    rules.addAll(BASE_RULES);
    rules.addAll(ABSTRACT_RULES);
    rules.addAll(ABSTRACT_RELATIONAL_RULES);
    rules.addAll(CONSTANT_REDUCTION_RULES);
    rules.add(FILTER_SUB_QUERY_TO_CORRELATE);
    rules.add(JOIN_SUB_QUERY_TO_CORRELATE);
    rules.add(PROJECT_SUB_QUERY_TO_CORRELATE);

    // Essential Enumerable conversion + physical rules
    rules.add(EnumerableRules.ENUMERABLE_PROJECT_RULE);
    rules.add(EnumerableRules.ENUMERABLE_FILTER_RULE);
    rules.add(EnumerableRules.ENUMERABLE_JOIN_RULE);
    rules.add(EnumerableRules.ENUMERABLE_AGGREGATE_RULE);
    rules.add(EnumerableRules.ENUMERABLE_SORT_RULE);
    rules.add(EnumerableRules.ENUMERABLE_LIMIT_RULE);
    rules.add(EnumerableRules.ENUMERABLE_VALUES_RULE);
    rules.add(EnumerableRules.ENUMERABLE_TABLE_SCAN_RULE);
    rules.add(EnumerableRules.ENUMERABLE_TABLE_FUNCTION_SCAN_RULE);
    rules.add(EnumerableRules.ENUMERABLE_UNION_RULE);
    rules.add(EnumerableRules.ENUMERABLE_INTERSECT_RULE);
    rules.add(EnumerableRules.ENUMERABLE_MINUS_RULE);
    rules.add(EnumerableRules.ENUMERABLE_WINDOW_RULE);
    rules.add(EnumerableRules.ENUMERABLE_CALC_RULE);
    rules.add(EnumerableRules.ENUMERABLE_CORRELATE_RULE);
    rules.add(EnumerableRules.ENUMERABLE_TABLE_MODIFICATION_RULE);
    rules.add(EnumerableRules.ENUMERABLE_MATCH_RULE);
    rules.add(EnumerableRules.ENUMERABLE_REPEAT_UNION_RULE);
    rules.add(EnumerableRules.ENUMERABLE_TABLE_SPOOL_RULE);

    return Frameworks.newConfigBuilder()
        .parserConfig(SqlParser.config().withLex(Lex.MYSQL_ANSI))
        .defaultSchema(rootSchema)
        .traitDefs(
            ConventionTraitDef.INSTANCE,
            org.apache.calcite.rel.RelDistributionTraitDef.INSTANCE
        )
        .ruleSets(RuleSets.ofList(rules.build()))
        .build();
  }

  private static Planner newPlanner(FrameworkConfig config)
  {
    return Frameworks.getPlanner(config);
  }

  @Test
  void generateTpchEnumerablePlans()
  {
    final TpchSchema tpchSchema = new TpchSchema(0.01, 1, 1, false);
    final SchemaPlus rootSchema = Frameworks.createRootSchema(true);
    rootSchema.add("tpch", tpchSchema);

    final Properties props = new Properties();
    props.setProperty(CalciteConnectionProperty.CASE_SENSITIVE.camelName(), "false");

    final FrameworkConfig baseConfig = frameworkConfig(rootSchema);

    for (int i = 0; i < QUERY_ARRAY.length; i++) {
      final String query = QUERY_ARRAY[i];
      try (Planner planner = newPlanner(baseConfig)) {
        try {
          final SqlNode parsed = planner.parse(query);
          final SqlNode validated = planner.validate(parsed);
          final RelRoot root = planner.rel(validated);

          // Request Enumerable convention at the root
          final RelTraitSet desired = planner.getEmptyTraitSet()
              .replace(EnumerableConvention.INSTANCE);

          final RelNode optimized = planner.transform(0, desired, root.rel);

          final String text = RelOptUtil.dumpPlan(
              "", optimized, SqlExplainFormat.TEXT, SqlExplainLevel.EXPPLAN_ATTRIBUTES);

          System.out.printf("[Q%d] Enumerable Physical Plan:%n%s%n", i + 1, text);
        }
        catch (Throwable e) {
          System.err.printf(
              "Failed to generate enumerable plan for TPC-H Query %d: %s%n",
              i + 1, Throwables.getStackTraceAsString(e));
          // throw e;
        }
      }
      catch (Exception ignore) {
      }
    }
  }
}
