package io.floci.aws.services.dynamodb;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Answers of DynamoDB in us-east-1. */
class DynamoDbNullAttributeValuesTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            PutItem | {"TableName":"Missing","Item":{"pk":A,"b":null}} | The supplied Item contains a null AttributeValue: b is null
            PutItem | {"TableName":"Missing","Item":{"pk":null}} | The supplied Item contains a null AttributeValue: pk is null
            PutItem | {"TableName":"Missing","Item":{"pk":A,"b":{"L":[null]}}} | The supplied Item contains a null AttributeValue
            PutItem | {"TableName":"Missing","Item":{"pk":A,"b":{"M":{"x":null}}}} | The supplied Item contains a null AttributeValue: x is null
            PutItem | {"TableName":"Missing","Item":{"pk":A,"b":{"M":{"x":{"L":[null]}}}}} | The supplied Item contains a null AttributeValue
            PutItem | {"TableName":"Missing","Item":{"pk":A,"b":{"L":[{"M":{"x":null}}]}}} | The supplied Item contains a null AttributeValue: x is null
            PutItem | {"TableName":"Missing","Item":{"pk":A,"b":{"S":null}}} | Supplied AttributeValue is empty, must contain exactly one of the supported datatypes
            PutItem | {"TableName":"Missing","Item":{"pk":A,"b":{"SS":["a",null]}}} | One or more parameter values were invalid: An string set may not have a null string as a member
            PutItem | {"TableName":"Missing","Item":{"pk":A,"b":{"NS":[null]}}} | One or more parameter values were invalid: Numeric sets may not contain null
            PutItem | {"TableName":"Missing","Item":{"pk":A,"b":{"BS":[null]}}} | One or more parameter values were invalid: Binary sets may not contain null or empty values
            PutItem | {"TableName":"Missing","Item":{"a":null,"b":{"N":"abc"}}} | The supplied Item contains a null AttributeValue: a is null
            PutItem | {"TableName":"Missing","Item":{"a":{"N":"abc"},"b":null}} | The parameter cannot be converted to a numeric value: abc
            PutItem | {"TableName":"Missing","Item":{"":null}} | The supplied Item contains a null AttributeValue:  is null
            PutItem | {"TableName":"Missing","Item":{"pk":A,"b":{"L":[{"N":"abc"},null]}}} | The parameter cannot be converted to a numeric value: abc
            PutItem | {"TableName":"Missing","Item":{"pk":A,"b":{"L":[null,{"N":"abc"}]}}} | The supplied Item contains a null AttributeValue
            GetItem | {"TableName":"Missing","Key":{"pk":null}} | The supplied Item contains a null AttributeValue: pk is null
            DeleteItem | {"TableName":"Missing","Key":{"pk":null}} | The supplied Item contains a null AttributeValue: pk is null
            UpdateItem | {"TableName":"Missing","Key":{"pk":null}} | The supplied Item contains a null AttributeValue: pk is null
            GetItem | {"TableName":"Missing","Key":{"pk":{"L":[null]}}} | The supplied Item contains a null AttributeValue
            BatchGetItem | {"RequestItems":{"Missing":{"Keys":[{"pk":null}]}}} | The supplied Item contains a null AttributeValue: pk is null
            BatchGetItem | {"RequestItems":{"Missing":{"Keys":[{"pk":{"L":[null]}}]}}} | The supplied Item contains a null AttributeValue
            BatchWriteItem | {"RequestItems":{"Missing":[{"PutRequest":{"Item":{"pk":null}}}]}} | The supplied Item contains a null AttributeValue: pk is null
            BatchWriteItem | {"RequestItems":{"Missing":[{"PutRequest":{"Item":{"pk":A,"b":{"L":[null]}}}}]}} | The supplied Item contains a null AttributeValue
            BatchWriteItem | {"RequestItems":{"Missing":[{"PutRequest":{"Item":{"pk":A,"b":{"M":{"x":null}}}}}]}} | The supplied Item contains a null AttributeValue: x is null
            BatchWriteItem | {"RequestItems":{"Missing":[{"DeleteRequest":{"Key":{"pk":A,"sk":null}}}]}} | The supplied Item contains a null AttributeValue: sk is null
            TransactWriteItems | {"TransactItems":[{"Put":{"TableName":"Missing","Item":{"pk":null}}}]} | The supplied Item contains a null AttributeValue: pk is null
            TransactWriteItems | {"TransactItems":[{"Put":{"TableName":"Missing","Item":{"pk":A,"b":{"M":{"x":null}}}}}]} | The supplied Item contains a null AttributeValue: x is null
            TransactGetItems | {"TransactItems":[{"Get":{"TableName":"Missing","Key":{"pk":null}}}]} | The supplied Item contains a null AttributeValue: pk is null
            TransactWriteItems | {"TransactItems":[{"Delete":{"TableName":"Missing","Key":{"pk":null}}}]} | The supplied Item contains a null AttributeValue: pk is null
            TransactWriteItems | {"TransactItems":[{"Update":{"TableName":"Missing","Key":{"pk":null},"UpdateExpression":"SET b = :p","ExpressionAttributeValues":{":p":A}}}]} | The supplied Item contains a null AttributeValue: pk is null
            Scan | {"TableName":"Missing","ExclusiveStartKey":{"pk":null}} | The provided starting key is invalid: The supplied Item contains a null AttributeValue: pk is null
            Scan | {"TableName":"Missing","ExclusiveStartKey":{"pk":A,"b":{"L":[null]}}} | The provided starting key is invalid: The supplied Item contains a null AttributeValue
            Scan | {"TableName":"Missing","ExclusiveStartKey":{"pk":A,"b":{"SS":[null]}}} | The provided starting key is invalid: One or more parameter values were invalid: An string set may not have a null string as a member
            Scan | {"TableName":"Missing","ExclusiveStartKey":{"pk":A,"b":{"BS":[null]}}} | The provided starting key is invalid: One or more parameter values were invalid: Binary sets may not contain null or empty values
            Scan | {"TableName":"Missing","ExclusiveStartKey":{"pk":A,"b":{"NS":[null]}}} | One or more parameter values were invalid: Numeric sets may not contain null
            Scan | {"TableName":"Missing","ExclusiveStartKey":{"a":{"N":"abc"},"b":null}} | The parameter cannot be converted to a numeric value: abc
            PutItem | {"TableName":"Missing","Item":{"pk":A},"ConditionExpression":"a = :p","ExpressionAttributeValues":{":p":null}} | ExpressionAttributeValues contains invalid value: The supplied Item contains a null AttributeValue for key :p
            PutItem | {"TableName":"Missing","Item":{"pk":A},"ConditionExpression":"a = :p","ExpressionAttributeValues":{":p":{"L":[null]}}} | ExpressionAttributeValues contains invalid value: The supplied Item contains a null AttributeValue for key :p
            PutItem | {"TableName":"Missing","Item":{"pk":A},"ConditionExpression":"a = :p","ExpressionAttributeValues":{":p":{"M":{"x":null}}}} | ExpressionAttributeValues contains invalid value: The supplied Item contains a null AttributeValue: x is null for key :p
            Query | {"TableName":"Missing","KeyConditionExpression":"pk = :p","ExpressionAttributeValues":{":p":{"M":{"x":null}}}} | ExpressionAttributeValues contains invalid value: The supplied Item contains a null AttributeValue: x is null for key :p
            Scan | {"TableName":"Missing","FilterExpression":"a = :p","ExpressionAttributeValues":{":p":{"L":[null]}}} | ExpressionAttributeValues contains invalid value: The supplied Item contains a null AttributeValue for key :p
            UpdateItem | {"TableName":"Missing","Key":{"pk":A},"UpdateExpression":"SET b = :p","ExpressionAttributeValues":{":p":{"M":{"x":null}}}} | ExpressionAttributeValues contains invalid value: The supplied Item contains a null AttributeValue: x is null for key :p
            TransactWriteItems | {"TransactItems":[{"Put":{"TableName":"Missing","Item":{"pk":A},"ConditionExpression":"a = :p","ExpressionAttributeValues":{":p":{"M":{"x":null}}}}}]} | ExpressionAttributeValues contains invalid value: The supplied Item contains a null AttributeValue: x is null for key :p
            PutItem | {"TableName":"Missing","Item":{"pk":A},"Expected":{"a":{"Value":{"L":[null]}}}} | The supplied Item contains a null AttributeValue
            PutItem | {"TableName":"Missing","Item":{"pk":A},"Expected":{"a":{"Value":{"M":{"x":null}}}}} | The supplied Item contains a null AttributeValue: x is null
            UpdateItem | {"TableName":"Missing","Key":{"pk":A},"AttributeUpdates":{"a":{"Action":"PUT","Value":{"M":{"x":null}}}}} | The supplied Item contains a null AttributeValue: x is null
            ExecuteStatement | {"Statement":"SELECT * FROM \\"Missing\\" WHERE pk = ?","Parameters":[null]} | The supplied Item contains a null AttributeValue
            ExecuteStatement | {"Statement":"SELECT * FROM \\"Missing\\" WHERE pk = ?","Parameters":[{"L":[null]}]} | The supplied Item contains a null AttributeValue
            ExecuteStatement | {"Statement":"SELECT * FROM \\"Missing\\" WHERE pk = ?","Parameters":[{"M":{"x":null}}]} | The supplied Item contains a null AttributeValue: x is null
            ExecuteTransaction | {"TransactStatements":[{"Statement":"SELECT * FROM \\"Missing\\" WHERE pk = ?","Parameters":[null]}]} | The supplied Item contains a null AttributeValue
            PutItem | {"TableName":"Missing","Item":{"pk":null},"ReturnValues":"X"} | 1 validation error detected: Value 'X' at 'returnValues' failed to satisfy constraint: Member must satisfy enum value set: [ALL_NEW, UPDATED_OLD, ALL_OLD, NONE, UPDATED_NEW]
            GetItem | {"TableName":"Missing","Key":{"pk":null},"ReturnConsumedCapacity":"X"} | 1 validation error detected: Value 'X' at 'returnConsumedCapacity' failed to satisfy constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]
            Scan | {"TableName":"Missing","ExclusiveStartKey":{"pk":null},"Limit":0} | 1 validation error detected: Value '0' at 'limit' failed to satisfy constraint: Member must have value greater than or equal to 1
            PutItem | {"TableName":"Missing","Item":{"pk":A,"b":{"L":[null]}},"ReturnValues":"X"} | 1 validation error detected: Value 'X' at 'returnValues' failed to satisfy constraint: Member must satisfy enum value set: [ALL_NEW, UPDATED_OLD, ALL_OLD, NONE, UPDATED_NEW]
            PutItem | {"TableName":"Missing","Item":{"pk":A,"b":{"SS":["a","a",null]}}} | One or more parameter values were invalid: An string set may not have a null string as a member
            Scan | {"TableName":"Missing","FilterExpression":"a = :p","ExpressionAttributeValues":{":p":{"SS":["a","a",null]}}} | ExpressionAttributeValues contains invalid value: One or more parameter values were invalid: An string set may not have a null string as a member for key :p
            ExecuteStatement | {"Statement":"SELECT * FROM \\"Missing\\" WHERE pk = ?","Parameters":[{"SS":["",null]}]} | One or more parameter values were invalid: An string set may not have a null string as a member
            PutItem | {"TableName":"Missing","Item":{"pk":A,"b":{"SS":[null,"a","a"]}},"ReturnValues":"X"} | 1 validation error detected: Value 'X' at 'returnValues' failed to satisfy constraint: Member must satisfy enum value set: [ALL_NEW, UPDATED_OLD, ALL_OLD, NONE, UPDATED_NEW]
            PutItem | {"TableName":"Missing","Item":{"pk":A,"b":{"NS":["abc",null]}}} | The parameter cannot be converted to a numeric value: abc
            PutItem | {"TableName":"Missing","Item":{"pk":A,"b":{"NS":[null,"abc"]}}} | One or more parameter values were invalid: Numeric sets may not contain null
            PutItem | {"TableName":"Missing","Item":{"pk":A,"b":{"NS":["1","1.0",null]}}} | Input collection contains duplicates
            PutItem | {"TableName":"Missing","Item":{"pk":A,"b":{"NS":["1",null,"1"]}}} | One or more parameter values were invalid: Numeric sets may not contain null
            PutItem | {"TableName":"Missing","Item":{"pk":A,"b":{"NS":["",null]}}} | The parameter cannot be converted to a numeric value
            Scan | {"TableName":"Missing","FilterExpression":"a = :p","ExpressionAttributeValues":{":p":{"NS":["1","1",null]}}} | ExpressionAttributeValues contains invalid value: Input collection contains duplicates for key :p
            Scan | {"TableName":"Missing","ExclusiveStartKey":{"pk":A,"b":{"NS":["1","1",null]}}} | Input collection contains duplicates
            ExecuteStatement | {"Statement":"SELECT * FROM \\"Missing\\" WHERE pk = ?","Parameters":[{"NS":["1",null]}]} | One or more parameter values were invalid: Numeric sets may not contain null
            PutItem | {"TableName":"Missing","Item":{"pk":A,"b":{"BS":["AA==","AA==",null]}}} | One or more parameter values were invalid: Binary sets may not contain null or empty values
            ExecuteStatement | {"Statement":"SELECT * FROM \\"Missing\\" WHERE pk = ?","Parameters":[{"BS":["AA==",null]}]} | One or more parameter values were invalid: Binary sets may not contain null or empty values
            Scan | {"TableName":"Missing","FilterExpression":"a = :p","ExpressionAttributeValues":{":p":{"BS":["AA==",null]}}} | ExpressionAttributeValues contains invalid value: One or more parameter values were invalid: Binary sets may not contain null or empty values for key :p
            PutItem | {"TableName":"Missing","Item":{"pk":A,"b":{"B":null}}} | Supplied AttributeValue is empty, must contain exactly one of the supported datatypes
            ExecuteStatement | {"Statement":"SELECT * FROM \\"Missing\\" WHERE pk = ?","Parameters":[{"B":null}]} | Supplied AttributeValue is empty, must contain exactly one of the supported datatypes
            PutItem | {"TableName":"Missing","Item":{"pk":null},"ExpressionAttributeNames":{"#a":"a"}} | ExpressionAttributeNames can only be specified when using expressions
            PutItem | {"TableName":"Missing","Item":{"pk":null},"ConditionExpression":"a = :p","ExpressionAttributeValues":{":p":{"N":"abc"}}} | The supplied Item contains a null AttributeValue: pk is null
            TransactWriteItems | {"TransactItems":[{"Put":{"TableName":"Missing","Item":{"pk":A},"ConditionExpression":"a = ","ExpressionAttributeValues":{":p":null}}}]} | ExpressionAttributeValues contains invalid value: The supplied Item contains a null AttributeValue for key :p
            Scan | {"TableName":"Missing","FilterExpression":"a = ","ExclusiveStartKey":{"pk":null}} | The provided starting key is invalid: The supplied Item contains a null AttributeValue: pk is null
            PutItem | {"TableName":"Missing","Item":{"pk":A},"Expected":{"a":{"ComparisonOperator":"IN","AttributeValueList":[A,null]}}} | The supplied Item contains a null AttributeValue
            UpdateItem | {"TableName":"Missing","Key":{"pk":A},"Expected":{"a":{"ComparisonOperator":"IN","AttributeValueList":[null,{"N":"abc"}]}}} | The supplied Item contains a null AttributeValue
            Scan | {"TableName":"Missing","ScanFilter":{"a":{"ComparisonOperator":"IN","AttributeValueList":[A,null]}}} | The supplied Item contains a null AttributeValue
            BatchGetItem | {"RequestItems":{"Missing":{"Keys":[{"pk":A},{"pk":A},{"pk":null}]}}} | Provided list of item keys contains duplicates
            BatchGetItem | {"RequestItems":{"Missing":{"Keys":[{"pk":null},{"pk":A},{"pk":A}]}}} | The supplied Item contains a null AttributeValue: pk is null
            BatchGetItem | {"RequestItems":{"Missing":{"Keys":[{"pk":{"NULL":true}},{"pk":null}]}}} | The supplied Item contains a null AttributeValue: pk is null
            BatchGetItem | {"RequestItems":{"Missing":{"Keys":[{"pk":{"S":"a","X":"y"}},{"pk":A},{"pk":{"N":"abc"}}]}}} | Provided list of item keys contains duplicates
            BatchGetItem | {"RequestItems":{"Missing":{"Keys":[{"pk":{"S":"a","X":"y"}},{"pk":{"N":"abc"}},{"pk":A}]}}} | The parameter cannot be converted to a numeric value: abc
            BatchGetItem | {"RequestItems":{"Missing":{"Keys":[{"pk":{"N":"abc"}},{"pk":A},{"pk":A}]}}} | Provided list of item keys contains duplicates
            BatchGetItem | {"RequestItems":{"Missing":{"Keys":[{"pk":{"S":"b","X":"y"}},{"pk":{"NULL":true}},{"pk":{"NULL":true}}]}}} | Provided list of item keys contains duplicates
            TransactWriteItems | {"TransactItems":[null]} | TransactItems can't be null
            TransactWriteItems | {"TransactItems":[{"Put":{"TableName":"Missing","Item":{"pk":A}}},null]} | TransactItems can't be null
            TransactWriteItems | {"TransactItems":[{"Put":{"TableName":"a!","Item":{"pk":A}}},null]} | TransactItems can't be null
            TransactWriteItems | {"TransactItems":[{"Put":{"TableName":"arn:aws:dynamodb:us-east-1:111122223333:table/x","Item":{"pk":A}}},null]} | TransactItems can't be null
            TransactWriteItems | {"TransactItems":[null,{}]} | TransactItems can't be null
            TransactWriteItems | {"TransactItems":[{},null]} | Invalid Request: TransactWriteRequest should contain Delete or Put or Update request
            TransactWriteItems | {"TransactItems":[null,{"Put":{"Item":{"pk":A}}}]} | 1 validation error detected: Value null at 'transactItems.2.member.put.tableName' failed to satisfy constraint: Member must not be null
            TransactWriteItems | {"TransactItems":[null],"ReturnConsumedCapacity":"X"} | 1 validation error detected: Value 'X' at 'returnConsumedCapacity' failed to satisfy constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]
            TransactGetItems | {"TransactItems":[{"Get":{"TableName":"Missing","Key":{"pk":A}}},null]} | TransactItems can't be null
            TransactGetItems | {"TransactItems":[null,{}]} | 1 validation error detected: Value null at 'transactItems.2.member.get' failed to satisfy constraint: Member must not be null
            ExecuteTransaction | {"TransactStatements":[{"Statement":"SELECT * FROM \\"Missing\\" WHERE pk = ?","Parameters":[A]},null]} | ExecuteTransaction can not have empty statement.
            ExecuteTransaction | {"TransactStatements":[null,{}]} | 1 validation error detected: Value null at 'transactStatements.2.member.statement' failed to satisfy constraint: Member must not be null
            BatchExecuteStatement | {"Statements":[{"Statement":"SELECT * FROM \\"Missing\\" WHERE pk = ?","Parameters":[A]},null]} |
            BatchExecuteStatement | {"Statements":[null,{}]} | 1 validation error detected: Value null at 'statements.2.member.statement' failed to satisfy constraint: Member must not be null
            """)
    void aNullAttributeValueIsRefused(String action, String body, String message) {
        assertEquals(message, DynamoDbRefusals.messageOf(action, body));
    }
}
