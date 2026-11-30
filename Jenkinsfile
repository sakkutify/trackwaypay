pipeline {
    agent { label 'trackwaypay-docker' }

    options {
        skipDefaultCheckout()
        disableConcurrentBuilds()
        timeout(time: 20, unit: 'MINUTES')
    }

    environment {
        COMPOSE_PROJECT_NAME = 'trackwaypay-jenkins'
    }

    stages {
        stage('Checkout') {
            steps {
                checkout scm
            }
        }

        stage('Start test services') {
            steps {
                sh 'docker compose --profile app config --quiet'
                sh 'docker compose up -d --wait postgres redis'
                sh 'docker compose exec -T postgres createdb -U trackwaypay trackwaypay_test'
            }
        }

        stage('Backend integration tests') {
            environment {
                TRACKWAYPAY_DB_URL = 'jdbc:postgresql://127.0.0.1:5432/trackwaypay_test'
                TRACKWAYPAY_DB_USER = 'trackwaypay'
                TRACKWAYPAY_DB_PASSWORD = 'trackwaypay-local'
            }
            steps {
                sh 'sh ./gradlew --no-daemon clean check'
            }
            post {
                always {
                    junit allowEmptyResults: true, testResults: 'build/test-results/test/TEST-*.xml'
                }
            }
        }

        stage('Build and start full stack') {
            steps {
                sh 'docker compose --profile app up -d --build --wait'
            }
        }

        stage('End-to-end smoke test') {
            steps {
                sh 'node scripts/compose-smoke.mjs'
            }
        }
    }

    post {
        unsuccessful {
            sh returnStatus: true, script: 'docker compose --profile app logs --no-color'
        }
        cleanup {
            sh 'docker compose --profile app down --volumes --remove-orphans'
        }
    }
}
