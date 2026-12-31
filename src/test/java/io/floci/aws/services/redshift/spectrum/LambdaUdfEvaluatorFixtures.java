package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.storage.AccountAwareStorageBackend;

import static org.mockito.Mockito.mock;

/** Evaluators for tests of statement preparation, which never reach Lambda or SageMaker. */
final class LambdaUdfEvaluatorFixtures {

    private LambdaUdfEvaluatorFixtures() {
    }

    static LambdaUdfEvaluator evaluator(ExternalFunctionRegistry functions) {
        return evaluator(functions,
                new ModelRegistry(AccountAwareStorageBackend.<ModelBinding>inMemory("000000000000")));
    }

    static LambdaUdfEvaluator evaluator(ExternalFunctionRegistry functions, ModelRegistry models) {
        return new LambdaUdfEvaluator(functions, models, mock(LambdaUdfInvoker.class), mock(RedshiftMlInvoker.class));
    }
}
